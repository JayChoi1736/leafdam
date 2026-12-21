-- Delete against edit at the server (docs/sync-conflicts.md CF-2, CF-3; SYNC-07, SYNC-08, SYNC-09).
-- Two devices of account A: one deletes, the other, still on the old versions, edits or records.
-- A single row deleted and edited; a whole plant deleted with the records its device knew; a
-- child written under a deleted plant; the plant brought back; the conflicts of a plant delete
-- (a live child the device did not know, one it knew in another version, a stale plant version);
-- what children may look like; and the request record when the same request is sent again.
-- Everything is rolled back, so every statement of a test file shares one now(): an "earlier"
-- tombstone is made by moving its deleted_at back with the stamping trigger switched off.
begin;
create extension if not exists pgtap with schema extensions;
select plan(71);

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

-- Request ids cccccccc-...-<n>.
create function tests.req(n int) returns uuid language sql as $$
  select ('cccccccc-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid
$$;

-- Row ids d<kind>000000-...-<n in hex>: d1 plants, d2 schedules, d3 care events, d4 growth
-- records, d5 photos, d6 care event request ids.
create function tests.id(kind text, n int) returns uuid language sql as $$
  select (case kind when 'plant' then 'd1' when 'schedule' then 'd2' when 'event' then 'd3'
                    when 'record' then 'd4' when 'photo' then 'd5' else 'd6' end
          || '000000-0000-4000-8000-' || lpad(to_hex(n), 12, '0'))::uuid
$$;

-- A row as the device sends it: its id, the signed-in owner, and the given columns.
create function tests.row(id uuid, cols jsonb default '{}') returns jsonb language sql as $$
  select jsonb_build_object('id', id, 'user_id', auth.uid()) || cols
$$;

create function tests.plant(n int, name text default '몬스테라') returns jsonb language sql as $$
  select tests.row(tests.id('plant', n), jsonb_build_object('name', name))
$$;

create function tests.schedule(n int, plant int) returns jsonb language sql as $$
  select tests.row(tests.id('schedule', n), jsonb_build_object(
    'plant_id', tests.id('plant', plant), 'interval_days', 7, 'next_due_on', '2026-12-28'))
$$;

create function tests.event(n int, plant int) returns jsonb language sql as $$
  select tests.row(tests.id('event', n), jsonb_build_object(
    'plant_id', tests.id('plant', plant), 'request_id', tests.id('request', n), 'kind', 'completed',
    'occurred_at', '2026-12-20 09:00+09'))
$$;

create function tests.record(n int, plant int) returns jsonb language sql as $$
  select tests.row(tests.id('record', n), jsonb_build_object(
    'plant_id', tests.id('plant', plant), 'record_date', '2026-12-20', 'memo', '새순',
    'client_created_at', '2026-12-20 09:05+09'))
$$;

-- Photo metadata of a record: pending, or uploaded with the object path under the owner's folder.
create function tests.photo_path(n int) returns text language sql as $$
  select '00000000-0000-4000-8000-0000000000d1/' || tests.id('photo', n)
$$;

create function tests.photo(n int, rec int, uploaded boolean default false) returns jsonb language sql as $$
  select tests.row(tests.id('photo', n), jsonb_build_object(
    'record_id', tests.id('record', rec), 'byte_size', 1024, 'client_added_at', '2026-12-20 09:06+09')
    || case when uploaded then jsonb_build_object('upload_state', 'uploaded', 'object_path', tests.photo_path(n))
            else '{}' end)
$$;

-- Every answer, under a label, so a resend can be compared with what the first send got.
create table tests.answers (label text primary key, answer jsonb not null);

create function tests.send(label text, request int, table_name text, op text, base_version bigint,
                           row_data jsonb, children jsonb default null)
returns jsonb language plpgsql as $$
declare
  got jsonb := public.sync_write(tests.req(request), table_name, op, base_version, row_data, children);
begin
  insert into tests.answers values (label, got);
  return got;
end;
$$;

create function tests.answer(label text) returns jsonb language sql as $$
  select answer from tests.answers where label = $1
$$;

-- Create a row that is not on the server yet; returns the status.
create function tests.put(request int, table_name text, row_data jsonb) returns text language sql as $$
  select tests.send('put ' || request, request, table_name, 'upsert', null, row_data) ->> 'status'
$$;

-- The plant, its schedules, events, records and the photos of its records, tombstones included.
create function tests.family(p int)
returns table (tbl text, id uuid, server_version bigint, deleted_at timestamptz) language sql as $$
  select 'plants', t.id, t.server_version, t.deleted_at
    from public.plants t where t.id = tests.id('plant', p)
  union all
  select 'watering_schedules', t.id, t.server_version, t.deleted_at
    from public.watering_schedules t where t.plant_id = tests.id('plant', p)
  union all
  select 'care_events', t.id, t.server_version, t.deleted_at
    from public.care_events t where t.plant_id = tests.id('plant', p)
  union all
  select 'growth_records', t.id, t.server_version, t.deleted_at
    from public.growth_records t where t.plant_id = tests.id('plant', p)
  union all
  select 'growth_photos', t.id, t.server_version, t.deleted_at
    from public.growth_photos t
    join public.growth_records g on g.user_id = t.user_id and g.id = t.record_id
   where g.plant_id = tests.id('plant', p)
$$;

-- What the device knew of plant 2 (PB) when it deleted it: its schedule, two events, three records.
create function tests.pb_children() returns jsonb language sql as $$
  select jsonb_build_object(
    'watering_schedules', jsonb_build_object(tests.id('schedule', 2), 1),
    'care_events', jsonb_build_object(tests.id('event', 3), 1, tests.id('event', 4), 2),
    'growth_records', jsonb_build_object(tests.id('record', 1), 1, tests.id('record', 2), 1,
                                         tests.id('record', 3), 1))
$$;

grant select, insert on tests.answers to authenticated;
grant execute on all functions in schema tests to anon, authenticated, service_role;

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-0000000000d1', 'a@leafdam.test', 'authenticated', 'authenticated'),
  ('00000000-0000-4000-8000-0000000000d2', 'b@leafdam.test', 'authenticated', 'authenticated');

-- The two uploaded photos of plant PB have their objects in storage.
select set_config('storage.allow_delete_query', 'true', true);
insert into storage.objects (bucket_id, name, owner_id)
  select 'growth-photos', tests.photo_path(n), '00000000-0000-4000-8000-0000000000d1' from generate_series(2, 3) n;

-- ---------------------------------------------------------------------------------------------
-- The function.
-- ---------------------------------------------------------------------------------------------

select has_function('public', 'sync_write', array['uuid', 'text', 'text', 'bigint', 'jsonb', 'jsonb'],
  'rpc/sync_write takes the children of a plant delete');

select hasnt_function('public', 'sync_write', array['uuid', 'text', 'text', 'bigint', 'jsonb'],
  'the five-argument sync_write is gone, so a call cannot reach a version without the rules');

select is(
  (select prosecdef and proconfig = array['search_path=""'] from pg_proc
    where oid = 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)'::regprocedure),
  true, 'sync_write still runs as its owner with an empty search_path');

select is(
  array[has_function_privilege('authenticated', 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute'),
        has_function_privilege('anon', 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute')],
  array[true, false], 'signed-in users may call it, signed-out requests may not');

select tests.act_as('00000000-0000-4000-8000-0000000000d1');

-- ---------------------------------------------------------------------------------------------
-- SYNC-07: device A deletes care event E1 (version 1); device B edits it on version 1.
-- ---------------------------------------------------------------------------------------------

select is(
  array[tests.put(1, 'plants', tests.plant(1)), tests.put(2, 'care_events', tests.event(1, 1))],
  array['applied', 'applied'], 'A has plant PA and its care event E1 at version 1');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('delete E1', 3, 'care_events', 'delete', 1, tests.row(tests.id('event', 1))) a $$,
  $$ values ('applied', 2, true) $$,
  'SYNC-07 device A''s delete makes E1 a tombstone at version 2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null, a ? 'plant'
       from tests.send('stale edit E1', 4, 'care_events', 'upsert', 1,
                       tests.row(tests.id('event', 1), '{"occurred_at": "2026-12-20 08:00+09"}')) a $$,
  $$ values ('conflict', 2, true, false) $$,
  'SYNC-07 device B''s edit on version 1 is a conflict whose row is the tombstone');

select results_eq(
  $$ select deleted_at is not null, occurred_at, server_version from public.care_events
      where id = tests.id('event', 1) $$,
  $$ values (true, '2026-12-20 09:00+09'::timestamptz, 2::bigint) $$,
  'SYNC-07 the stale edit neither brought E1 back nor changed it');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at', a->'row'->>'id'
       from tests.send('revive E1', 5, 'care_events', 'upsert', 2,
                       tests.row(tests.id('event', 1), '{"occurred_at": "2026-12-20 08:00+09"}')) a $$,
  $$ values ('applied', 3, null::text, tests.id('event', 1)::text) $$,
  'SYNC-07 device B''s upsert on the tombstone''s version brings E1 back with the same id at version 3');

select results_eq(
  $$ select e->>'server_version', e->>'deleted_at',
            (select count(*)::int from public.care_events where id = tests.id('event', 1))
       from jsonb_array_elements(public.read_own_rows() -> 'care_events') e
      where e->>'id' = tests.id('event', 1)::text $$,
  $$ values ('3', null::text, 1) $$,
  'SYNC-07 read_own_rows shows E1 live at version 3, and there is still one E1');

-- ---------------------------------------------------------------------------------------------
-- SYNC-08: device B edits E2 (version 2); device A, still on version 1, deletes it.
-- ---------------------------------------------------------------------------------------------

select is(tests.put(6, 'care_events', tests.event(2, 1)), 'applied', 'E2 is on the server at version 1');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int
       from tests.send('edit E2', 7, 'care_events', 'upsert', 1,
                       tests.row(tests.id('event', 2), '{"occurred_at": "2026-12-20 08:30+09"}')) a $$,
  $$ values ('applied', 2) $$,
  'SYNC-08 device B''s edit of E2 makes version 2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at', (a->'row'->>'occurred_at')::timestamptz
       from tests.send('delete E2 on v1', 8, 'care_events', 'delete', 1, tests.row(tests.id('event', 2))) a $$,
  $$ values ('conflict', 2, null::text, '2026-12-20 08:30+09'::timestamptz) $$,
  'SYNC-08 device A''s delete on version 1 is a conflict showing the live row with the edit');

select results_eq(
  $$ select deleted_at, server_version from public.care_events where id = tests.id('event', 2) $$,
  $$ values (null::timestamptz, 2::bigint) $$,
  'SYNC-08 E2 is still live at version 2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('delete E2 on v2', 9, 'care_events', 'delete', 2, tests.row(tests.id('event', 2))) a $$,
  $$ values ('applied', 3, true) $$,
  'SYNC-08 device A deletes on version 2: tombstone at version 3');

-- ---------------------------------------------------------------------------------------------
-- Plant PB with a schedule, two events, three records with a photo each. Event E6 was deleted
-- on its own a day before the plant is.
-- ---------------------------------------------------------------------------------------------

select is(
  array[tests.put(10, 'plants', tests.plant(2, '고무나무')),
        tests.put(11, 'watering_schedules', tests.schedule(2, 2)),
        tests.put(12, 'care_events', tests.event(3, 2)),
        tests.put(13, 'care_events', tests.event(4, 2)),
        tests.put(14, 'care_events', tests.event(6, 2)),
        tests.put(15, 'growth_records', tests.record(1, 2)),
        tests.put(16, 'growth_records', tests.record(2, 2)),
        tests.put(17, 'growth_records', tests.record(3, 2)),
        tests.put(18, 'growth_photos', tests.photo(1, 1)),
        tests.put(19, 'growth_photos', tests.photo(2, 2, true)),
        tests.put(20, 'growth_photos', tests.photo(3, 3, true))],
  array_fill('applied'::text, array[11]),
  'PB, its schedule, E3, E4, E6, three records and three photos are on the server at version 1');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int
       from tests.send('edit E4', 21, 'care_events', 'upsert', 1,
                       tests.row(tests.id('event', 4), '{"occurred_at": "2026-12-20 08:00+09"}')) a $$,
  $$ values ('applied', 2) $$,
  'E4 is at version 2, E3 at version 1');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('delete E6', 22, 'care_events', 'delete', 1, tests.row(tests.id('event', 6))) a $$,
  $$ values ('applied', 2, true) $$,
  'E6 is deleted on its own at version 2');

-- The day before: E6's tombstone gets an earlier deleted_at (the trigger would stamp now()).
reset role;
alter table public.care_events disable trigger stamp_server_columns;
update public.care_events set deleted_at = now() - interval '1 day' where id = tests.id('event', 6);
alter table public.care_events enable trigger stamp_server_columns;
select tests.act_as('00000000-0000-4000-8000-0000000000d1');

select is(
  (select deleted_at < now() from public.care_events where id = tests.id('event', 6)), true,
  'E6''s tombstone is older than the plant delete to come');

-- ---------------------------------------------------------------------------------------------
-- SYNC-09 server side: device A deletes PB knowing exactly what is live under it.
-- ---------------------------------------------------------------------------------------------

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null, a ? 'children'
       from tests.send('delete PB', 23, 'plants', 'delete', 1, tests.row(tests.id('plant', 2)),
                       tests.pb_children()) a $$,
  $$ values ('applied', 2, true, false) $$,
  'CF-3 deleting PB with exactly its live children applies at version 2 (E6, a tombstone, needs no entry)');

select results_eq(
  $$ select tbl, id, server_version, deleted_at is not null from tests.family(2) order by tbl, id $$,
  $$ values ('care_events', tests.id('event', 3), 2::bigint, true),
            ('care_events', tests.id('event', 4), 3::bigint, true),
            ('care_events', tests.id('event', 6), 2::bigint, true),
            ('growth_photos', tests.id('photo', 1), 2::bigint, true),
            ('growth_photos', tests.id('photo', 2), 2::bigint, true),
            ('growth_photos', tests.id('photo', 3), 2::bigint, true),
            ('growth_records', tests.id('record', 1), 2::bigint, true),
            ('growth_records', tests.id('record', 2), 2::bigint, true),
            ('growth_records', tests.id('record', 3), 2::bigint, true),
            ('plants', tests.id('plant', 2), 2::bigint, true),
            ('watering_schedules', tests.id('schedule', 2), 2::bigint, true) $$,
  'CF-3 the plant, its schedule, events, records and photos are tombstones, each one version higher; E6 kept its version');

select results_eq(
  $$ select count(distinct deleted_at)::int, bool_and(deleted_at is not null) from tests.family(2) f
      where not (f.tbl = 'care_events' and f.id = tests.id('event', 6)) $$,
  $$ values (1, true) $$,
  'CF-3 everything deleted with the plant shares the plant''s deleted_at');

select results_eq(
  $$ select (select count(*)::int from jsonb_array_elements(public.read_own_rows() -> 'plants') p
              where p->>'id' = tests.id('plant', 2)::text and p->>'deleted_at' is not null),
            (select count(*)::int from jsonb_array_elements(public.read_own_rows() -> 'care_events') e
              where e->>'plant_id' = tests.id('plant', 2)::text and e->>'deleted_at' is not null),
            (select count(*)::int from jsonb_array_elements(public.read_own_rows() -> 'growth_photos') h
              where h->>'deleted_at' is not null and h->>'record_id' in
                    (tests.id('record', 1)::text, tests.id('record', 2)::text, tests.id('record', 3)::text)) $$,
  $$ values (1, 3, 3) $$,
  'tombstones stay: read_own_rows lists the plant, its three events and its three photos as deleted');

select is(
  tests.send('delete PB again', 23, 'plants', 'delete', 1, tests.row(tests.id('plant', 2)), tests.pb_children()),
  tests.answer('delete PB'),
  'SYNC-03 the same plant delete resent gets the recorded answer');

select throws_ok(
  $$ select public.sync_write(tests.req(23), 'plants', 'delete', 1, tests.row(tests.id('plant', 2)),
                              '{"care_events": {}}') $$,
  '22023', 'request_id was already used for a different write',
  'the same request_id with other children is a different write and is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(23), 'plants', 'delete', 1, tests.row(tests.id('plant', 2))) $$,
  '22023', 'request_id was already used for a different write',
  'the same request_id without the children it was recorded with is refused too');

-- A request recorded before children existed has no children key; sent again with children null
-- it is still the same request.
reset role;
insert into private.sync_requests (user_id, request_id, request, answer) values
  ('00000000-0000-4000-8000-0000000000d1', tests.req(24),
   jsonb_build_object('table_name', 'plants', 'op', 'delete', 'base_version', 1,
                      'row_data', jsonb_build_object('id', tests.id('plant', 2),
                                                     'user_id', '00000000-0000-4000-8000-0000000000d1')),
   '{"status": "conflict", "server_version": 2, "row": null}');
select tests.act_as('00000000-0000-4000-8000-0000000000d1');

select is(
  tests.send('old form resent', 24, 'plants', 'delete', 1, tests.row(tests.id('plant', 2))),
  '{"status": "conflict", "server_version": 2, "row": null}',
  'a request recorded without children and sent again with children null gets its recorded answer');

-- ---------------------------------------------------------------------------------------------
-- Device B writes under the deleted plant (CF-2): conflicts that carry the plant, no writes.
-- ---------------------------------------------------------------------------------------------

select results_eq(
  $$ select a->>'status', jsonb_typeof(a->'server_version'), jsonb_typeof(a->'row'), a->'plant'->>'id',
            a->'plant'->>'deleted_at' is not null, a->'plant'->>'server_version'
       from tests.send('create E5 under PB', 25, 'care_events', 'upsert', null, tests.event(5, 2)) a $$,
  $$ values ('conflict', 'null', 'null', tests.id('plant', 2)::text, true, '2') $$,
  'CF-2 a new event for the deleted plant is a conflict with no row and the plant''s tombstone');

select is(
  (select count(*)::int from public.care_events where id = tests.id('event', 5)), 0,
  'CF-2 the refused event was not created');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null, a->'plant'->>'id'
       from tests.send('edit E3 under PB', 26, 'care_events', 'upsert', 2,
                       tests.row(tests.id('event', 3), '{"occurred_at": "2026-12-19 09:00+09"}')) a $$,
  $$ values ('conflict', 2, true, tests.id('plant', 2)::text) $$,
  'CF-2 an edit of E3, even on its tombstone''s version, is a conflict with the child''s tombstone and the plant');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'id', a->'plant'->>'id'
       from tests.send('delete E4 under PB', 27, 'care_events', 'delete', 3, tests.row(tests.id('event', 4))) a $$,
  $$ values ('conflict', 3, tests.id('event', 4)::text, tests.id('plant', 2)::text) $$,
  'CF-2 a delete of E4 is a conflict with the plant too');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'plant'->>'id'
       from tests.send('edit schedule under PB', 28, 'watering_schedules', 'upsert', 2,
                       tests.row(tests.id('schedule', 2), '{"interval_days": 3}')) a $$,
  $$ values ('conflict', 2, tests.id('plant', 2)::text) $$,
  'CF-2 a change of the plant''s schedule is a conflict with the plant');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'plant'->>'id'
       from tests.send('edit record under PB', 29, 'growth_records', 'upsert', 2,
                       tests.row(tests.id('record', 2), '{"memo": "잎이 늘었다"}')) a $$,
  $$ values ('conflict', 2, tests.id('plant', 2)::text) $$,
  'CF-2 a change of a growth record is a conflict with the plant');

select results_eq(
  $$ select a->>'status', jsonb_typeof(a->'row'), a->'plant'->>'id'
       from tests.send('create photo under PB', 30, 'growth_photos', 'upsert', null, tests.photo(4, 1)) a $$,
  $$ values ('conflict', 'null', tests.id('plant', 2)::text) $$,
  'CF-2 new photo metadata on a record of the deleted plant is a conflict with the plant');

select results_eq(
  $$ select (select count(*)::int from tests.family(2)),
            (select count(*)::int from public.growth_photos where id = tests.id('photo', 4)),
            (select count(*)::int from tests.family(2) where deleted_at is null) $$,
  $$ values (11, 0, 0) $$,
  'CF-2 the refused writes added nothing and nothing under PB is live');

select is(
  tests.send('create E5 under PB again', 25, 'care_events', 'upsert', null, tests.event(5, 2)),
  tests.answer('create E5 under PB'),
  'a refused child write sent again gets the recorded answer');

select tests.act_as('00000000-0000-4000-8000-0000000000d2');

select throws_ok(
  $$ select public.sync_write(tests.req(31), 'care_events', 'upsert', null, tests.event(8, 2)) $$,
  '23503', null,
  'account B writing under A''s plant id gets the foreign key error, not A''s tombstone');

select tests.act_as('00000000-0000-4000-8000-0000000000d1');

-- ---------------------------------------------------------------------------------------------
-- Bringing PB back (CF-2 5b): what was deleted with it returns, what was deleted before does not.
-- The object of uploaded photo H2 was removed from storage in between.
-- ---------------------------------------------------------------------------------------------

reset role;
delete from storage.objects where bucket_id = 'growth-photos' and name = tests.photo_path(2);
select tests.act_as('00000000-0000-4000-8000-0000000000d1');

select is(
  (select array_agg(name) from storage.objects where bucket_id = 'growth-photos'),
  array[tests.photo_path(3)],
  'only the object of photo H3 is left in storage');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at', a->'row'->>'name'
       from tests.send('revive PB', 32, 'plants', 'upsert', 2,
                       tests.row(tests.id('plant', 2), '{"name": "고무나무 새순"}')) a $$,
  $$ values ('applied', 3, null::text, '고무나무 새순') $$,
  'CF-2 an upsert on the plant''s tombstone version brings PB back at version 3');

select results_eq(
  $$ select tbl, id, server_version, deleted_at is null from tests.family(2) order by tbl, id $$,
  $$ values ('care_events', tests.id('event', 3), 3::bigint, true),
            ('care_events', tests.id('event', 4), 4::bigint, true),
            ('care_events', tests.id('event', 6), 2::bigint, false),
            ('growth_photos', tests.id('photo', 1), 3::bigint, true),
            ('growth_photos', tests.id('photo', 2), 2::bigint, false),
            ('growth_photos', tests.id('photo', 3), 3::bigint, true),
            ('growth_records', tests.id('record', 1), 3::bigint, true),
            ('growth_records', tests.id('record', 2), 3::bigint, true),
            ('growth_records', tests.id('record', 3), 3::bigint, true),
            ('plants', tests.id('plant', 2), 3::bigint, true),
            ('watering_schedules', tests.id('schedule', 2), 3::bigint, true) $$,
  'CF-2 what was deleted with PB is live again one version up; E6 (deleted before) and H2 (uploaded, object gone) stay tombstones');

-- CF-3: nothing under PB changed a value while it was deleted and brought back, so a device that
-- saw neither still writes a change it made on the version before them. E4 was changed at version 2.
select results_eq(
  $$ select tbl, id, content_version from (
       select 'care_events' tbl, id, content_version from public.care_events where plant_id = tests.id('plant', 2)
       union all select 'growth_records', id, content_version from public.growth_records where plant_id = tests.id('plant', 2)
       union all select 'watering_schedules', id, content_version from public.watering_schedules where plant_id = tests.id('plant', 2)) t
      order by 1, 2 $$,
  $$ values ('care_events', tests.id('event', 3), 1::bigint),
            ('care_events', tests.id('event', 4), 2::bigint),
            ('care_events', tests.id('event', 6), 1::bigint),
            ('growth_records', tests.id('record', 1), 1::bigint),
            ('growth_records', tests.id('record', 2), 1::bigint),
            ('growth_records', tests.id('record', 3), 1::bigint),
            ('watering_schedules', tests.id('schedule', 2), 1::bigint) $$,
  'CF-3 the rows that came back with PB keep the content_version of their last change');

select is(
  tests.put(33, 'care_events', tests.event(7, 2)), 'applied',
  'after the revive a new event for PB is applied');

-- ---------------------------------------------------------------------------------------------
-- Plant delete conflicts. PC has a schedule S3, an event EC1 and an event EC2 deleted on its own.
-- ---------------------------------------------------------------------------------------------

select is(
  array[tests.put(40, 'plants', tests.plant(3, '알로에')),
        tests.put(41, 'watering_schedules', tests.schedule(3, 3)),
        tests.put(42, 'care_events', tests.event(11, 3)),
        tests.put(43, 'care_events', tests.event(12, 3))],
  array_fill('applied'::text, array[4]),
  'PC with its schedule and two events is on the server');

select is(
  tests.send('delete EC2', 44, 'care_events', 'delete', 1, tests.row(tests.id('event', 12))) ->> 'status',
  'applied', 'EC2 is deleted on its own');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is null,
            jsonb_array_length(a->'children'->'watering_schedules'),
            jsonb_array_length(a->'children'->'care_events'),
            jsonb_array_length(a->'children'->'growth_records')
       from tests.send('PC without children', 45, 'plants', 'delete', 1, tests.row(tests.id('plant', 3))) a $$,
  $$ values ('conflict', 1, true, 1, 1, 0) $$,
  'CF-3 a plant delete without children while live children exist is a conflict listing them (the tombstoned EC2 not)');

select results_eq(
  $$ select a->'children'->'watering_schedules'->0 = (select to_jsonb(s) from public.watering_schedules s
                                                       where s.id = tests.id('schedule', 3)),
            a->'children'->'care_events'->0 = (select to_jsonb(e) from public.care_events e
                                                where e.id = tests.id('event', 11)),
            a->'row' = (select to_jsonb(p) from public.plants p where p.id = tests.id('plant', 3))
       from tests.answer('PC without children') a $$,
  $$ values (true, true, true) $$,
  'CF-3 the listed children and the plant are the rows as the server stores them');

select results_eq(
  $$ select count(*)::int, count(*) filter (where deleted_at is null)::int from tests.family(3) $$,
  $$ values (4, 3) $$,
  'CF-3 the conflict tombstoned nothing: only EC2 is deleted');

select results_eq(
  $$ select a->>'status', jsonb_array_length(a->'children'->'care_events')
       from tests.send('PC unknown child', 46, 'plants', 'delete', 1, tests.row(tests.id('plant', 3)),
                       jsonb_build_object('watering_schedules', jsonb_build_object(tests.id('schedule', 3), 1))) a $$,
  $$ values ('conflict', 1) $$,
  'CF-3 a live child the device did not list (EC1) is a conflict');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int
       from tests.send('edit EC1', 47, 'care_events', 'upsert', 1,
                       tests.row(tests.id('event', 11), '{"occurred_at": "2026-12-20 08:00+09"}')) a $$,
  $$ values ('applied', 2) $$,
  'device B edits EC1 to version 2');

select results_eq(
  $$ select a->>'status', a->'children'->'care_events'->0->>'server_version'
       from tests.send('PC old version', 48, 'plants', 'delete', 1, tests.row(tests.id('plant', 3)),
                       jsonb_build_object('watering_schedules', jsonb_build_object(tests.id('schedule', 3), 1),
                                          'care_events', jsonb_build_object(tests.id('event', 11), 1))) a $$,
  $$ values ('conflict', '2') $$,
  'CF-3 a child the device knew in another version (EC1 at 1, now 2) is a conflict showing version 2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int
       from tests.send('rename PC', 49, 'plants', 'upsert', 1,
                       tests.row(tests.id('plant', 3), '{"name": "알로에 베라"}')) a $$,
  $$ values ('applied', 2) $$,
  'device B renames PC to version 2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int,
            (select array_agg(c->>'id' order by c->>'id') from jsonb_array_elements(a->'children'->'care_events') c),
            jsonb_array_length(a->'children'->'watering_schedules'), jsonb_array_length(a->'children'->'growth_records')
       from tests.send('PC stale plant', 50, 'plants', 'delete', 1, tests.row(tests.id('plant', 3)),
                       jsonb_build_object('watering_schedules', jsonb_build_object(tests.id('schedule', 3), 1),
                                          'care_events', jsonb_build_object(tests.id('event', 11), 2))) a $$,
  $$ values ('conflict', 2, array[tests.id('event', 11)::text], 1, 0) $$,
  'SYNC-08 a plant delete on a stale plant version is a conflict that still lists the live records');

select results_eq(
  $$ select count(*)::int, count(*) filter (where deleted_at is null)::int from tests.family(3) $$,
  $$ values (4, 3) $$,
  'the three conflicts tombstoned nothing');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('delete PC', 51, 'plants', 'delete', 2, tests.row(tests.id('plant', 3)),
                       jsonb_build_object(
                         'watering_schedules', jsonb_build_object(tests.id('schedule', 3), 1),
                         'care_events', jsonb_build_object(tests.id('event', 11), 2, tests.id('event', 12), 99),
                         'growth_records', jsonb_build_object(tests.id('record', 99), 3))) a $$,
  $$ values ('applied', 3, true) $$,
  'CF-3 entries for a tombstoned child (EC2, wrong version) and for a row the server lacks are ignored');

select results_eq(
  $$ select tbl, id, server_version, deleted_at is not null from tests.family(3) order by tbl, id $$,
  $$ values ('care_events', tests.id('event', 11), 3::bigint, true),
            ('care_events', tests.id('event', 12), 2::bigint, true),
            ('plants', tests.id('plant', 3), 3::bigint, true),
            ('watering_schedules', tests.id('schedule', 3), 2::bigint, true) $$,
  'PC and its live children are tombstones; EC2, already one, kept its version');

-- PD has only an event that was deleted on its own: no live child, children null.
select is(
  array[tests.put(60, 'plants', tests.plant(4, '선인장')), tests.put(61, 'care_events', tests.event(13, 4))],
  array['applied', 'applied'], 'PD with one event is on the server');

select is(
  tests.send('delete ED', 62, 'care_events', 'delete', 1, tests.row(tests.id('event', 13))) ->> 'status',
  'applied', 'ED is deleted on its own');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('delete PD', 63, 'plants', 'delete', 1, tests.row(tests.id('plant', 4))) a $$,
  $$ values ('applied', 2, true) $$,
  'CF-3 children null with no live child means the device knew none: the delete applies');

select results_eq(
  $$ select tbl, server_version, deleted_at is not null from tests.family(4) order by tbl $$,
  $$ values ('care_events', 2::bigint, true), ('plants', 2::bigint, true) $$,
  'PD and ED are tombstones; ED was not touched again');

-- ---------------------------------------------------------------------------------------------
-- children: where it is allowed and what it looks like.
-- ---------------------------------------------------------------------------------------------

select throws_ok(
  $$ select public.sync_write(tests.req(70), 'plants', 'upsert', 3, tests.plant(2), '{}') $$,
  '22023', 'children is only for deleting a plant', 'children on a plant upsert is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(71), 'care_events', 'delete', 3, tests.row(tests.id('event', 3)), '{}') $$,
  '22023', 'children is only for deleting a plant', 'children on a delete of another table is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(72), 'plants', 'delete', 3, tests.row(tests.id('plant', 2)), '[]') $$,
  '22023', 'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'children as an array is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(73), 'plants', 'delete', 3, tests.row(tests.id('plant', 2)),
                              '{"growth_photos": {}}') $$,
  '22023', 'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'a table other than the child tables is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(74), 'plants', 'delete', 3, tests.row(tests.id('plant', 2)),
                              jsonb_build_object('care_events', jsonb_build_object(tests.id('event', 3), '1'))) $$,
  '22023', 'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'a version that is not a number is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(75), 'plants', 'delete', 3, tests.row(tests.id('plant', 2)),
                              jsonb_build_object('care_events', jsonb_build_object(tests.id('event', 3), 1.5))) $$,
  '22023', 'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'a version that is not a whole number is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(76), 'plants', 'delete', 3, tests.row(tests.id('plant', 2)),
                              '{"care_events": {"not-an-id": 1}}') $$,
  '22023', 'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'an id that is not a uuid is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(77), 'plants', 'delete', 3, tests.row(tests.id('plant', 2)),
                              '{"care_events": []}') $$,
  '22023', 'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'a table entry that is not an object is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(78), 'plants', 'delete', 3,
                              '{"id": "d1000000-0000-4000-8000-000000000002",
                                "user_id": "00000000-0000-4000-8000-0000000000d2"}', '[]') $$,
  '42501', 'permission denied', 'the owner is checked before children is looked at');

-- ---------------------------------------------------------------------------------------------
-- Tombstones stay until the account goes.
-- ---------------------------------------------------------------------------------------------

reset role;

select is(
  (select count(*)::int from private.sync_requests
    where user_id = '00000000-0000-4000-8000-0000000000d1' and request_id between tests.req(70) and tests.req(78)),
  0, 'refused requests are not recorded');

select results_eq(
  $$ select count(*)::int, count(*) filter (where deleted_at is not null)::int from
       (select deleted_at from public.plants union all select deleted_at from public.watering_schedules
        union all select deleted_at from public.care_events union all select deleted_at from public.growth_records
        union all select deleted_at from public.growth_photos) t $$,
  $$ values (21, 9) $$,
  'no row was ever removed: 21 rows are on the server, 9 of them tombstones');

delete from auth.users where id = '00000000-0000-4000-8000-0000000000d1';

select results_eq(
  $$ select (select count(*)::int from public.plants), (select count(*)::int from public.care_events),
            (select count(*)::int from public.growth_photos),
            (select count(*)::int from private.sync_requests) $$,
  $$ values (0, 0, 0, 0) $$,
  'deleting the account removes the tombstones and the request records with it');

select * from finish();
rollback;
