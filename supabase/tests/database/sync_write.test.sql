-- Version-checked, idempotent writes through rpc/sync_write (docs/supabase-local.md).
-- SYNC-nn are the cases of docs/sync-acceptance-scenarios.md, CF-n the conflict policy.
-- "Device A" and "device B" are two devices of account A: same session user, each sending the
-- base_version it last saw. Account B is a different user. Everything is rolled back.
begin;
create extension if not exists pgtap with schema extensions;
select plan(57);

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
  if uid is null then
    perform set_config('role', 'anon', true);
    perform set_config('request.jwt.claims', '{"role": "anon"}', true);
  else
    perform tests.ensure_session(uid);
    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claims', json_build_object('sub', uid, 'role', 'authenticated', 'session_id', uid)::text, true);
  end if;
end;
$$;

-- Request ids aaaaaaaa-...-<n>.
create function tests.req(n int) returns uuid language sql as $$
  select ('aaaaaaaa-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid
$$;

-- A row as the device sends it: its id, the signed-in owner, and the given columns.
create function tests.row(id text, cols jsonb default '{}') returns jsonb language sql as $$
  select jsonb_build_object('id', id, 'user_id', auth.uid()) || cols
$$;

-- Every answer, under a label, so a resend can be compared with what the first send got.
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

grant select, insert on tests.answers to authenticated;
grant execute on all functions in schema tests to anon, authenticated, service_role;

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-00000000000a', 'a@leafdam.test', 'authenticated', 'authenticated'),
  ('00000000-0000-4000-8000-00000000000b', 'b@leafdam.test', 'authenticated', 'authenticated');

-- ---------------------------------------------------------------------------------------------
-- The function and its record table.
-- ---------------------------------------------------------------------------------------------

select has_function('public', 'sync_write', array['uuid', 'text', 'text', 'bigint', 'jsonb', 'jsonb'],
  'rpc/sync_write exists');

select is(
  (select prosecdef and proconfig = array['search_path=""'] from pg_proc
    where oid = 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)'::regprocedure),
  true, 'sync_write runs as its owner with an empty search_path');

select is(
  array[has_function_privilege('authenticated', 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute'),
        has_function_privilege('anon', 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute')],
  array[true, false], 'signed-in users may call sync_write, signed-out requests may not');

select is(
  has_table_privilege('authenticated', 'private.sync_requests', 'select, insert, update, delete')
  or has_table_privilege('anon', 'private.sync_requests', 'select, insert, update, delete'),
  false, 'clients cannot read or change the request records');

-- ---------------------------------------------------------------------------------------------
-- Create, and the same create resent (SYNC-03a).
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000a');

select is(
  tests.send('create P1', 1, 'plants', 'upsert', null,
             tests.row('10000000-0000-4000-8000-000000000001',
                       '{"name": "몬스테라", "server_version": 99, "created_at": "2000-01-01"}')) - 'row',
  '{"status": "applied", "server_version": 1}',
  'a create (base_version null) applies at server_version 1; client server columns are ignored');

select results_eq(
  $$ select a->'row'->>'name', (a->'row'->>'created_at')::timestamptz = now() from tests.answer('create P1') a $$,
  $$ values ('몬스테라', true) $$,
  'the applied answer carries the row as stored');

select is(
  tests.send('create P1 again', 1, 'plants', 'upsert', null,
             tests.row('10000000-0000-4000-8000-000000000001',
                       '{"name": "몬스테라", "server_version": 99, "created_at": "2000-01-01"}')),
  tests.answer('create P1'),
  'SYNC-03a the same request resent gets exactly the first answer');

select results_eq(
  $$ select count(*)::int, max(server_version) from public.plants $$,
  $$ values (1, 1::bigint) $$,
  'SYNC-03a the resend created no second plant and did not raise the version');

select is(
  tests.send('create E1', 2, 'care_events', 'upsert', null,
             tests.row('30000000-0000-4000-8000-000000000001',
                       '{"plant_id": "10000000-0000-4000-8000-000000000001",
                         "request_id": "31000000-0000-4000-8000-000000000001", "kind": "completed",
                         "occurred_at": "2026-12-20 09:00+09", "recorded_on": "2026-12-20",
                         "recorded_zone_id": "Asia/Seoul"}')) ->> 'status',
  'applied', 'A records watering completion E1');

select is(
  tests.send('create E1 again', 2, 'care_events', 'upsert', null,
             tests.row('30000000-0000-4000-8000-000000000001',
                       '{"plant_id": "10000000-0000-4000-8000-000000000001",
                         "request_id": "31000000-0000-4000-8000-000000000001", "kind": "completed",
                         "occurred_at": "2026-12-20 09:00+09", "recorded_on": "2026-12-20",
                         "recorded_zone_id": "Asia/Seoul"}')),
  tests.answer('create E1'),
  'SYNC-03a the completion resent after a lost answer gets the first answer');

select is((select count(*)::int from public.care_events), 1, 'SYNC-03a one care event, not two');

select is(
  tests.send('create P1 by another request', 3, 'plants', 'upsert', null,
             tests.row('10000000-0000-4000-8000-000000000001', '{"name": "다른 이름"}')) - 'row',
  '{"status": "conflict", "server_version": 1}',
  'a different create for an id the server has is a conflict');

select is(tests.answer('create P1 by another request') -> 'row' ->> 'name', '몬스테라',
  'the conflict answer carries the server''s current values');

select throws_ok(
  $$ select public.sync_write(tests.req(1), 'plants', 'upsert', null,
                              tests.row('10000000-0000-4000-8000-000000000001', '{"name": "바뀐 내용"}')) $$,
  '22023', 'request_id was already used for a different write',
  'a request_id reused for a different write is refused (D-3 proposal)');

-- ---------------------------------------------------------------------------------------------
-- SYNC-06: both devices edit growth record G1 from version 1. A syncs first.
-- ---------------------------------------------------------------------------------------------

select is(
  tests.send('create G1', 10, 'growth_records', 'upsert', null,
             tests.row('40000000-0000-4000-8000-000000000001',
                       '{"plant_id": "10000000-0000-4000-8000-000000000001", "record_date": "2026-12-20",
                         "memo": "흙 마름", "client_created_at": "2026-12-20 09:05+09"}')) - 'row',
  '{"status": "applied", "server_version": 1}', 'A writes growth record G1 at version 1');

select is(
  tests.send('device A memo', 11, 'growth_records', 'upsert', 1,
             tests.row('40000000-0000-4000-8000-000000000001', '{"memo": "물 500ml"}')) - 'row',
  '{"status": "applied", "server_version": 2}',
  'SYNC-06 device A''s edit on version 1 applies and makes version 2');

select is(
  tests.send('device B memo', 12, 'growth_records', 'upsert', 1,
             tests.row('40000000-0000-4000-8000-000000000001', '{"memo": "물 300ml"}')) - 'row',
  '{"status": "conflict", "server_version": 2}',
  'SYNC-06 device B''s edit on version 1 is refused as a conflict with the current version 2');

select is(tests.answer('device B memo') -> 'row' ->> 'memo', '물 500ml',
  'SYNC-06 the conflict answer shows device B the server value to compare');

select results_eq(
  $$ select memo, server_version from public.growth_records where id = '40000000-0000-4000-8000-000000000001' $$,
  $$ values ('물 500ml', 2::bigint) $$,
  'SYNC-06 device B''s stale edit did not overwrite device A''s value (5a: the server keeps it)');

select is(
  tests.send('device B memo again', 12, 'growth_records', 'upsert', 1,
             tests.row('40000000-0000-4000-8000-000000000001', '{"memo": "물 300ml"}')),
  tests.answer('device B memo'),
  'a conflicted request resent gets exactly its first answer');

select is(
  tests.send('device B date', 13, 'growth_records', 'upsert', 1,
             tests.row('40000000-0000-4000-8000-000000000001', '{"record_date": "2026-12-19"}')) ->> 'status',
  'conflict', 'CF-1 a stale edit of a different field is a conflict too, never merged');

select is(
  tests.send('device B keeps own', 14, 'growth_records', 'upsert', 2,
             tests.row('40000000-0000-4000-8000-000000000001', '{"memo": "물 300ml"}')) - 'row',
  '{"status": "applied", "server_version": 3}',
  'SYNC-06 5b device B keeps its value by writing again on version 2');

select is(
  tests.send('device B memo after the row moved', 12, 'growth_records', 'upsert', 1,
             tests.row('40000000-0000-4000-8000-000000000001', '{"memo": "물 300ml"}')),
  tests.answer('device B memo'),
  'the conflicted request resent after the row moved to version 3 gets its first answer (version 2), not the latest row');

select throws_ok(
  $$ select public.sync_write(tests.req(12), 'growth_records', 'upsert', 3,
                              tests.row('40000000-0000-4000-8000-000000000001', '{"memo": "물 300ml"}')) $$,
  '22023', 'request_id was already used for a different write',
  'the write made after resolving a conflict is a new change: reusing the conflicted request_id is refused');

select results_eq(
  $$ select count(*)::int, min(memo), min(record_date), max(server_version) from public.growth_records $$,
  $$ values (1, '물 300ml', '2026-12-20'::date, 3::bigint) $$,
  'SYNC-06 one record, device B''s value at version 3, the stale date edit absent, nothing written by the resends');

select is(
  tests.send('device A memo resent', 11, 'growth_records', 'upsert', 1,
             tests.row('40000000-0000-4000-8000-000000000001', '{"memo": "물 500ml"}')),
  tests.answer('device A memo'),
  'SYNC-04 device A resending its applied edit gets the recorded answer, not a conflict');

select results_eq(
  $$ select memo, server_version from public.growth_records $$,
  $$ values ('물 300ml', 3::bigint) $$,
  'SYNC-04 the resend wrote nothing: no version raise, no overwrite of the newer value');

select is(
  tests.send('longest memo', 9, 'growth_records', 'upsert', null,
             tests.row('40000000-0000-4000-8000-000000000009',
                       jsonb_build_object('plant_id', '10000000-0000-4000-8000-000000000001', 'record_date', '2026-12-20',
                                          'memo', repeat('가', 4000), 'client_created_at', '2026-12-20 09:05+09')))
    -> 'row' ->> 'memo',
  repeat('가', 4000), 'a growth memo of 4000 characters is stored whole');

-- ---------------------------------------------------------------------------------------------
-- SYNC-08: device B edits E1 while device A, still on version 1, deletes it.
-- ---------------------------------------------------------------------------------------------

select is(
  tests.send('device B edits E1', 20, 'care_events', 'upsert', 1,
             tests.row('30000000-0000-4000-8000-000000000001', '{"occurred_at": "2026-12-20 08:30+09"}')) - 'row',
  '{"status": "applied", "server_version": 2}', 'SYNC-08 device B''s edit of E1 makes version 2');

select is(
  tests.send('device A deletes E1', 21, 'care_events', 'delete', 1,
             tests.row('30000000-0000-4000-8000-000000000001')) - 'row',
  '{"status": "conflict", "server_version": 2}',
  'SYNC-08 device A''s delete on version 1 is held back as a conflict');

select results_eq(
  $$ select a->'row'->>'deleted_at', (a->'row'->>'occurred_at')::timestamptz from tests.answer('device A deletes E1') a $$,
  $$ values (null::text, '2026-12-20 08:30+09'::timestamptz) $$,
  'SYNC-08 the conflict answer shows device A the live row with device B''s edit');

select results_eq(
  $$ select deleted_at, occurred_at, server_version from public.care_events
      where id = '30000000-0000-4000-8000-000000000001' $$,
  $$ values (null::timestamptz, '2026-12-20 08:30+09'::timestamptz, 2::bigint) $$,
  'SYNC-08 5b device B''s edit stays until device A decides');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('device A deletes E1 anyway', 22, 'care_events', 'delete', 2,
                       tests.row('30000000-0000-4000-8000-000000000001')) a $$,
  $$ values ('applied', 3, true) $$,
  'SYNC-08 5a device A deletes anyway on version 2: tombstone at version 3');

select is(
  tests.send('device A deletes E1 resent', 21, 'care_events', 'delete', 1,
             tests.row('30000000-0000-4000-8000-000000000001')),
  tests.answer('device A deletes E1'),
  'SYNC-08 the held-back delete resent after the tombstone gets its first conflict: the live row at version 2');

select results_eq(
  $$ select e->>'server_version', (e->>'deleted_at')::timestamptz = now()
       from jsonb_array_elements(public.read_own_rows() -> 'care_events') e
      where e->>'id' = '30000000-0000-4000-8000-000000000001' $$,
  $$ values ('3', true) $$,
  'a delete keeps the row as a tombstone with server time at version 3 (the resend wrote nothing), and reads return it');

-- ---------------------------------------------------------------------------------------------
-- A stale edit of a tombstoned row is a conflict (SYNC-07); restoring keeps the id (CF-2).
-- ---------------------------------------------------------------------------------------------

select is(
  tests.send('create P2', 30, 'plants', 'upsert', null,
             tests.row('10000000-0000-4000-8000-000000000002', '{"name": "스투키"}')) ->> 'status',
  'applied', 'A creates plant P2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('device A deletes P2', 31, 'plants', 'delete', 1,
                       tests.row('10000000-0000-4000-8000-000000000002')) a $$,
  $$ values ('applied', 2, true) $$,
  'device A deletes P2 on version 1: tombstone at version 2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null, a->'row'->>'name'
       from tests.send('device B edits P2', 32, 'plants', 'upsert', 1,
                       tests.row('10000000-0000-4000-8000-000000000002', '{"name": "스투키 큰 화분"}')) a $$,
  $$ values ('conflict', 2, true, '스투키') $$,
  'SYNC-07 device B''s stale edit of the tombstoned plant is a conflict showing the tombstone');

select results_eq(
  $$ select deleted_at is not null, name, server_version from public.plants
      where id = '10000000-0000-4000-8000-000000000002' $$,
  $$ values (true, '스투키', 2::bigint) $$,
  'SYNC-07 the stale edit neither brought the plant back nor changed it');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at', a->'row'->>'name'
       from tests.send('device B restores P2', 33, 'plants', 'upsert', 2,
                       tests.row('10000000-0000-4000-8000-000000000002', '{"name": "스투키 큰 화분"}')) a $$,
  $$ values ('applied', 3, null::text, '스투키 큰 화분') $$,
  'SYNC-07 5b an upsert on the tombstone''s version restores the plant with the same id');

select is(
  (select count(*)::int from public.plants where id = '10000000-0000-4000-8000-000000000002'),
  1, 'the restore made no copy');

select is(
  tests.send('edit of a row the server lacks', 34, 'plants', 'upsert', 5,
             tests.row('10000000-0000-4000-8000-0000000000ff', '{"name": "유령"}')),
  '{"status": "conflict", "server_version": null, "row": null}',
  'a write on a version of a row the server does not have is a conflict with no current row');

-- ---------------------------------------------------------------------------------------------
-- Requests refused before anything is looked up.
-- ---------------------------------------------------------------------------------------------

select throws_ok(
  $$ select public.sync_write(tests.req(40), 'plants', 'upsert', 1, '{"id": "10000000-0000-4000-8000-000000000001"}') $$,
  '42501', 'permission denied', 'a row without its owner is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(41), 'users', 'upsert', null, tests.row('10000000-0000-4000-8000-000000000003')) $$,
  '22023', 'unknown table: users', 'only the five synced tables can be written');

select throws_ok(
  $$ select public.sync_write(tests.req(42), 'plants', 'merge', 1, tests.row('10000000-0000-4000-8000-000000000001')) $$,
  '22023', 'op must be upsert or delete', 'op is upsert or delete');

select throws_ok(
  $$ select public.sync_write(tests.req(43), 'plants', 'delete', null, tests.row('10000000-0000-4000-8000-000000000001')) $$,
  '22023', 'a delete needs the base_version of the row it deletes', 'a delete names the version it deletes');

select throws_ok(
  $$ select public.sync_write(tests.req(44), 'plants', 'upsert', 1,
                              tests.row('10000000-0000-4000-8000-000000000001', '{"deleted_at": "2026-12-20"}')) $$,
  '22023', 'an upsert writes a live row; delete with op delete', 'an upsert cannot set the tombstone');

select throws_ok(
  $$ select public.sync_write(tests.req(45), 'plants', 'upsert', 1,
                              tests.row('10000000-0000-4000-8000-000000000001', '{"nickname": "몬"}')) $$,
  '22023', 'unknown column(s) for plants: nickname', 'a column the table does not have is refused, not dropped');

select throws_ok(
  $$ select public.sync_write(tests.req(46), 'plants', 'upsert', null, tests.row(null, '{"name": "이름만"}')) $$,
  '22023', 'row_data.id is required', 'a row needs its device-made id');

select throws_ok(
  $$ select public.sync_write(tests.req(47), 'care_events', 'upsert', null,
                              tests.row('30000000-0000-4000-8000-000000000009',
                                        '{"plant_id": "10000000-0000-4000-8000-0000000000ee",
                                          "request_id": "31000000-0000-4000-8000-000000000009",
                                          "kind": "completed", "occurred_at": "2026-12-20 09:00+09"}')) $$,
  '23503', null, 'table constraints still apply: an event for a plant the owner lacks fails');

-- ---------------------------------------------------------------------------------------------
-- Account B.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000b');

select throws_ok(
  $$ select public.sync_write(tests.req(50), 'plants', 'upsert', 1,
                              '{"id": "10000000-0000-4000-8000-000000000001",
                                "user_id": "00000000-0000-4000-8000-00000000000a", "name": "B가 덮어씀"}') $$,
  '42501', 'permission denied', 'AC-05 account B cannot write A''s plant');

select throws_ok(
  $$ select public.sync_write(tests.req(50), 'plants', 'upsert', 1,
                              '{"id": "10000000-0000-4000-8000-0000000000ff",
                                "user_id": "00000000-0000-4000-8000-00000000000a", "name": "B가 덮어씀"}') $$,
  '42501', 'permission denied', 'AC-05 the same refusal for an id A does not have');

select results_eq(
  $$ select a->>'status', a->'row'->>'user_id', a->'row'->>'name'
       from tests.send('B with A''s request id', 1, 'plants', 'upsert', null,
                       tests.row('10000000-0000-4000-8000-000000000001', '{"name": "스투키"}')) a $$,
  $$ values ('applied', '00000000-0000-4000-8000-00000000000b', '스투키') $$,
  'request ids are per account: B reusing A''s request id and plant id writes B''s own row, never A''s answer');

select tests.act_as(null);

select throws_ok(
  $$ select public.sync_write(tests.req(60), 'plants', 'upsert', null,
                              '{"id": "10000000-0000-4000-8000-000000000003",
                                "user_id": "00000000-0000-4000-8000-00000000000a", "name": "익명"}') $$,
  '42501', 'permission denied for function sync_write', 'AC-07 signed-out requests cannot call sync_write');

-- ---------------------------------------------------------------------------------------------
-- What the server kept.
-- ---------------------------------------------------------------------------------------------

reset role;

select is(
  (select array_agg(substr(request_id::text, 25)::int order by request_id) from private.sync_requests
    where user_id = '00000000-0000-4000-8000-00000000000a'),
  array[1, 2, 3, 9, 10, 11, 12, 13, 14, 20, 21, 22, 30, 31, 32, 33, 34],
  'applied writes and conflicts are recorded; refused requests are not');

select results_eq(
  $$ select (select name || '/' || server_version from public.plants
              where user_id = '00000000-0000-4000-8000-00000000000a' and id = '10000000-0000-4000-8000-000000000001'),
            (select name || '/' || server_version from public.plants
              where user_id = '00000000-0000-4000-8000-00000000000b' and id = '10000000-0000-4000-8000-000000000001') $$,
  $$ values ('몬스테라/1', '스투키/1') $$,
  'A''s plant is untouched by B''s writes; B''s same id is B''s own row');

delete from auth.users where id = '00000000-0000-4000-8000-00000000000a';

select results_eq(
  $$ select user_id, count(*)::int from private.sync_requests group by user_id $$,
  $$ values ('00000000-0000-4000-8000-00000000000b'::uuid, 1) $$,
  'deleting A''s account removes A''s request records and keeps B''s');

select * from finish();
rollback;
