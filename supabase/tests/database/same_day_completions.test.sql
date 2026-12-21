-- CF-4, SYNC-05 at the server (docs/sync-conflicts.md). Two devices of account A complete the same
-- watering offline. Both completions are kept as their own records; the second device's write of
-- the schedule on the old version is a conflict whose row has exactly the values it sent, which
-- the app settles without asking. "하나 지우기" deletes one completion on its version: one stays
-- live, the other is a tombstone that read_own_rows still lists so the other device takes it off.
-- The same deletion from the other device is a conflict whose row is already deleted, which the
-- app settles as done. Everything is rolled back.
begin;
create extension if not exists pgtap with schema extensions;
select plan(15);

create schema tests;
grant usage on schema tests to anon, authenticated, service_role;

-- A live session of uid (id uid), as a signed-in device has; requests without one are refused
-- (*_withdrawal.sql).
create function tests.ensure_session(uid uuid) returns void language sql security definer as $$
  insert into auth.sessions (id, user_id, created_at)
  select uid, uid, now() where exists (select from auth.users u where u.id = uid)
  on conflict (id) do nothing
$$;

create function tests.act_as(uid uuid) returns void language plpgsql as $$
begin
  perform tests.ensure_session(uid);
  perform set_config('role', 'authenticated', true);
  perform set_config('request.jwt.claims', json_build_object('sub', uid, 'role', 'authenticated', 'session_id', uid)::text, true);
end;
$$;

-- Request ids aaaaaaaa-...-<n>.
create function tests.req(n int) returns uuid language sql as $$
  select ('aaaaaaaa-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid
$$;

create function tests.row(id text, cols jsonb default '{}') returns jsonb language sql as $$
  select jsonb_build_object('id', id, 'user_id', auth.uid()) || cols
$$;

create table tests.answers (label text primary key, answer jsonb not null);

create function tests.send(label text, request int, table_name text, op text, base_version bigint, row_data jsonb)
returns jsonb language plpgsql as $$
declare
  got jsonb := public.sync_write(tests.req(request), table_name, op, base_version, row_data);
begin
  insert into tests.answers values (label, got);
  return got;
end;
$$;

create function tests.answer(label text) returns jsonb language sql as $$
  select answer from tests.answers where label = $1
$$;

-- A completion of plant P1's watering due 2027-01-12, recorded in Seoul at [at].
create function tests.completion(at text) returns jsonb language sql as $$
  select jsonb_build_object(
    'plant_id', '10000000-0000-4000-8000-000000000001', 'kind', 'completed', 'occurred_at', at,
    'recorded_on', '2027-01-12', 'recorded_zone_id', 'Asia/Seoul', 'closed_due_on', '2027-01-12',
    'due_after_on', '2027-01-19')
$$;

grant select, insert on tests.answers to authenticated;
grant execute on all functions in schema tests to anon, authenticated, service_role;

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-00000000000a', 'a@leafdam.test', 'authenticated', 'authenticated');

select tests.act_as('00000000-0000-4000-8000-00000000000a');

select is(
  tests.send('P1', 1, 'plants', 'upsert', null, tests.row('10000000-0000-4000-8000-000000000001', '{"name": "몬스테라"}'))
  ->> 'status', 'applied', 'plant P1 is on the server');

select is(
  tests.send('S1', 2, 'watering_schedules', 'upsert', null,
             tests.row('10000000-0000-4000-8000-000000000001',
                       '{"plant_id": "10000000-0000-4000-8000-000000000001", "interval_days": 7, "next_due_on": "2027-01-12"}'))
  - 'row', '{"status": "applied", "server_version": 1}', 'its schedule is due on 2027-01-12 at version 1');

-- Device A comes back first: its completion, then the schedule it moved on version 1.
select is(
  tests.send('A done', 3, 'care_events', 'upsert', null,
             tests.row('30000000-0000-4000-8000-00000000000a',
                       tests.completion('2027-01-12 08:00+09') || '{"request_id": "31000000-0000-4000-8000-00000000000a"}'))
  ->> 'status', 'applied', 'SYNC-05 device A''s completion is written');

select is(
  tests.send('A schedule', 4, 'watering_schedules', 'upsert', 1,
             tests.row('10000000-0000-4000-8000-000000000001',
                       '{"plant_id": "10000000-0000-4000-8000-000000000001", "interval_days": 7, "next_due_on": "2027-01-19"}'))
  - 'row', '{"status": "applied", "server_version": 2}', 'device A moves the schedule to 2027-01-19');

-- Device B comes back: its own completion of the same watering is another record.
select is(
  tests.send('B done', 5, 'care_events', 'upsert', null,
             tests.row('30000000-0000-4000-8000-00000000000b',
                       tests.completion('2027-01-12 08:05+09') || '{"request_id": "31000000-0000-4000-8000-00000000000b"}'))
  ->> 'status', 'applied', 'SYNC-05 device B''s completion of the same day is kept as its own record, not merged (CF-4)');

select is(
  tests.send('B schedule', 6, 'watering_schedules', 'upsert', 1,
             tests.row('10000000-0000-4000-8000-000000000001',
                       '{"plant_id": "10000000-0000-4000-8000-000000000001", "interval_days": 7, "next_due_on": "2027-01-19"}'))
  - 'row', '{"status": "conflict", "server_version": 2}', 'device B''s schedule write on version 1 is a conflict');

select results_eq(
  $$ select a -> 'row' ->> 'interval_days', a -> 'row' ->> 'next_due_on', a -> 'row' ->> 'deleted_at' from tests.answer('B schedule') a $$,
  $$ values ('7', '2027-01-19', null::text) $$,
  'the conflict row has exactly the values device B sent: nothing to choose (the app settles it)');

select results_eq(
  $$ select count(*)::int from public.care_events where deleted_at is null $$,
  $$ values (2) $$,
  'SYNC-05 two live completions on the same day');

-- 하나 지우기 on device B: the later completion, on the version it has.
select is(
  tests.send('B deletes its own', 7, 'care_events', 'delete', 1, tests.row('30000000-0000-4000-8000-00000000000b')) - 'row',
  '{"status": "applied", "server_version": 2}', 'CF-4 deleting one completion on its version applies');

select results_eq(
  $$ select id, deleted_at is not null, server_version from public.care_events order by occurred_at $$,
  $$ values ('30000000-0000-4000-8000-00000000000a'::uuid, false, 1::bigint),
            ('30000000-0000-4000-8000-00000000000b'::uuid, true, 2::bigint) $$,
  'one completion stays live; the other is a tombstone, not removed');

select results_eq(
  $$ select (r ->> 'id')::uuid, r ->> 'deleted_at' is not null
       from jsonb_array_elements(public.read_own_rows() -> 'care_events') r order by r ->> 'occurred_at' $$,
  $$ values ('30000000-0000-4000-8000-00000000000a'::uuid, false),
            ('30000000-0000-4000-8000-00000000000b'::uuid, true) $$,
  'rpc/read_own_rows lists the tombstone, so device A takes the record off');

-- Device A deletes the same record from version 1 too.
select is(
  tests.send('A deletes it too', 8, 'care_events', 'delete', 1, tests.row('30000000-0000-4000-8000-00000000000b'))
  ->> 'status', 'conflict', 'the same deletion on version 1 is a conflict');

select isnt(tests.answer('A deletes it too') -> 'row' ->> 'deleted_at', null,
  'its row is already deleted, which the app settles as done');

select results_eq(
  $$ select count(*)::int, max(server_version) from public.care_events where id = '30000000-0000-4000-8000-00000000000b' $$,
  $$ values (1, 2::bigint) $$,
  'the second deletion changed nothing');

select throws_ok(
  $$ select public.sync_write(tests.req(9), 'care_events', 'delete', null, tests.row('30000000-0000-4000-8000-00000000000a')) $$,
  '22023', 'a delete needs the base_version of the row it deletes',
  'a delete without the version it deletes is refused');

select * from finish();
rollback;
