-- Owner-only access to the Leafdam tables and the growth-photos bucket.
-- AC-nn are the access cases of docs/account-data-boundary.md (section 5).
-- A and B are two signed-in accounts; "signed out" is a request without a session (anon).
-- Clients write only through rpc/sync_write (version checks in sync_write.test.sql).
-- Everything runs in one transaction and is rolled back.
begin;
create extension if not exists pgtap with schema extensions;
select plan(73);

-- Helpers, rolled back with the rest. act_as(uid) makes the following statements run like a
-- request carrying uid's access token; act_as(null) like a request without one.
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

-- Rows the statement changed. Row level security hides other owners' rows, so a refused SQL
-- update or delete changes 0 rows instead of raising an error.
create function tests.affected(statement text) returns integer language plpgsql as $$
declare
  n integer;
begin
  execute statement;
  get diagnostics n = row_count;
  return n;
end;
$$;

-- Whether PostgREST's pre-request check refuses an HTTP request with this method and path for the
-- current role. The check never sees the query string, so it cannot depend on the target id.
create function tests.refused(method text, path text) returns boolean language plpgsql as $$
begin
  perform set_config('request.method', method, true);
  perform set_config('request.path', path, true);
  perform private.check_request();
  return false;
exception when insufficient_privilege then
  return true;
end;
$$;

-- Table paths times methods that the check does (refused = true) or does not refuse.
create function tests.table_requests(methods text[], refused boolean) returns text[] language sql as $$
  select array_agg(m || ' /' || t.tablename order by t.tablename, m)
    from pg_tables t, unnest(methods) m
   where t.schemaname = 'public' and tests.refused(m, '/' || t.tablename) = refused;
$$;

-- One client write through rpc/sync_write with request id bbbbbbbb-...-<n>; returns the status.
create function tests.write(request int, table_name text, op text, base_version bigint, row_data jsonb)
returns text language sql as $$
  select public.sync_write(('bbbbbbbb-0000-4000-8000-' || lpad(request::text, 12, '0'))::uuid,
                           table_name, op, base_version, row_data) ->> 'status'
$$;

grant execute on all functions in schema tests to anon, authenticated, service_role;

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-00000000000a', 'a@leafdam.test', 'authenticated', 'authenticated'),
  ('00000000-0000-4000-8000-00000000000b', 'b@leafdam.test', 'authenticated', 'authenticated');

-- The Storage API sets this for its own deletes; without it every SQL delete on storage.objects
-- raises before row level security is even consulted.
select set_config('storage.allow_delete_query', 'true', true);

-- ---------------------------------------------------------------------------------------------
-- Structure. Written over all public tables so a table added later without these rules fails.
-- ---------------------------------------------------------------------------------------------

select is(
  (select count(*)::int from pg_tables where schemaname = 'public'
     and tablename in ('plants', 'watering_schedules', 'care_events', 'growth_records', 'growth_photos')),
  5, 'the five synced tables exist');

select is(
  (select array_agg(c.relname::text order by c.relname) from pg_class c
     join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relkind = 'r' and not c.relrowsecurity),
  null, 'every public table has row level security on');

select is(
  (select array_agg(c.relname::text order by c.relname) from pg_class c
     join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relkind = 'r'
      and (select count(*) from pg_attribute a
            where a.attrelid = c.oid and not a.attisdropped
              and a.attname in ('id', 'user_id', 'created_at', 'updated_at', 'server_version', 'deleted_at')) <> 6),
  null, 'every public table has id, user_id, created_at, updated_at, server_version, deleted_at');

select is(
  (select array_agg(c.relname::text order by c.relname) from pg_class c
     join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relkind = 'r'
      and has_table_privilege('anon', c.oid, 'select, insert, update, delete, truncate, references, trigger')),
  null, 'signed-out requests (anon) have no privilege on any public table');

select is(
  (select array_agg(c.relname::text order by c.relname) from pg_class c
     join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relkind = 'r'
      and has_table_privilege('authenticated', c.oid, 'insert, update, delete, truncate')),
  null, 'signed-in users cannot insert, update or delete any public table directly; they write through rpc/sync_write');

select is(
  (select array_agg(p.oid::regprocedure::text order by p.oid::regprocedure::text) from pg_proc p
     join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public' and has_function_privilege('anon', p.oid, 'execute')),
  array['session_withdrawn(uuid)'],
  'signed-out requests (anon) can call no public function but session_withdrawn, which reads no account data (docs/withdrawal.md)');

select is(
  (select bool_or(c = 'pgrst.db_pre_request=private.check_request') from pg_db_role_setting s, unnest(s.setconfig) c
    where s.setrole = 'authenticator'::regrole and s.setdatabase = 0),
  true, 'PostgREST runs private.check_request before every request');

select is((select public from storage.buckets where id = 'growth-photos'), false, 'growth-photos bucket is private');

-- ---------------------------------------------------------------------------------------------
-- Requests refused before they run. No table path is open to clients; they write through
-- rpc/sync_write and read through rpc/read_own_rows. The answer depends on method and path only,
-- never on the target.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000b');

select is(tests.table_requests(array['GET', 'HEAD', 'POST', 'PATCH', 'PUT', 'DELETE'], false), null,
  'AC-03 signed-in clients cannot read, create, change or delete through any table path, whatever the id');

select is(tests.refused('POST', '/rpc/sync_write'), false, 'signed-in clients may call rpc/sync_write');

select is(tests.refused('POST', '/rpc/read_own_rows') or tests.refused('GET', '/rpc/read_own_rows'), false,
  'signed-in clients may call rpc/read_own_rows');

select tests.act_as('00000000-0000-4000-8000-00000000000a');

select is(tests.refused('GET', '/plants') and tests.refused('POST', '/plants'), true,
  'the owner''s direct table read and write are refused too');

select tests.act_as(null);

select is(tests.table_requests(array['GET', 'HEAD', 'POST', 'PATCH', 'PUT', 'DELETE'], false), null,
  'AC-07 signed-out requests cannot read or write through any table path');

select set_config('role', 'service_role', true);

select is(tests.table_requests(array['GET', 'PATCH'], true), null,
  'server-side jobs (service_role) are not limited by the check');

reset role;

-- ---------------------------------------------------------------------------------------------
-- A on A's own data: allowed (AC-01, AC-02).
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000a');

select is(
  tests.write(1, 'plants', 'upsert', null,
              '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "name": "몬스테라", "server_version": 99, "created_at": "2000-01-01", "deleted_at": null}'),
  'applied', 'AC-01 A creates a plant');

select is(
  tests.write(2, 'watering_schedules', 'upsert', null,
              '{"id": "20000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "plant_id": "10000000-0000-4000-8000-00000000000a", "interval_days": 7, "next_due_on": "2026-12-27"}'),
  'applied', 'AC-01 A creates a watering schedule');

select is(
  tests.write(3, 'care_events', 'upsert', null,
              '{"id": "30000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "plant_id": "10000000-0000-4000-8000-00000000000a", "request_id": "31000000-0000-4000-8000-00000000000a",
                "kind": "completed", "occurred_at": "2026-12-20 09:00+09", "recorded_on": "2026-12-20",
                "recorded_zone_id": "Asia/Seoul"}'),
  'applied', 'AC-01 A records a care event');

select is(
  tests.write(4, 'growth_records', 'upsert', null,
              '{"id": "40000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "plant_id": "10000000-0000-4000-8000-00000000000a", "record_date": "2026-12-20", "memo": "새 잎",
                "client_created_at": "2026-12-20 09:05+09"}'),
  'applied', 'AC-01 A writes a growth record');

select is(
  tests.write(5, 'growth_photos', 'upsert', null,
              '{"id": "50000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "record_id": "40000000-0000-4000-8000-00000000000a", "mime_type": "image/jpeg", "byte_size": 1024,
                "client_added_at": "2026-12-20 09:05+09"}'),
  'applied', 'AC-01 A adds photo metadata');

select lives_ok(
  $$ insert into storage.objects (bucket_id, name, owner_id)
     values ('growth-photos', '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg',
             '00000000-0000-4000-8000-00000000000a') $$,
  'AC-02 A uploads a photo object into their own folder');

select results_eq(
  $$ select (select count(*) from public.plants)::int, (select count(*) from public.watering_schedules)::int,
            (select count(*) from public.care_events)::int, (select count(*) from public.growth_records)::int,
            (select count(*) from public.growth_photos)::int,
            (select count(*) from storage.objects where bucket_id = 'growth-photos')::int $$,
  $$ values (1, 1, 1, 1, 1, 1) $$,
  'AC-01/AC-02 A reads back each own row and object');

select results_eq(
  $$ select k, (select array_agg(e->>'id') from jsonb_array_elements(v) e)
       from jsonb_each(public.read_own_rows()) as kv(k, v) order by k $$,
  $$ values ('care_completions', null),
            ('care_events', array['30000000-0000-4000-8000-00000000000a']),
            ('fertilizing_schedules', null),
            ('growth_photos', array['50000000-0000-4000-8000-00000000000a']),
            ('growth_records', array['40000000-0000-4000-8000-00000000000a']),
            ('plants', array['10000000-0000-4000-8000-00000000000a']),
            ('repotting_schedules', null),
            ('watering_schedules', array['20000000-0000-4000-8000-00000000000a']) $$,
  'AC-01 rpc/read_own_rows gives A every own row, per table');

select results_eq(
  $$ select server_version, created_at = now(), updated_at = now() from public.plants $$,
  $$ values (1::bigint, true, true) $$,
  'the server sets server_version, created_at and updated_at, ignoring client values');

select is(
  tests.write(6, 'plants', 'upsert', 1,
              '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "name": "몬스테라 델리시오사", "server_version": 99}'),
  'applied', 'AC-01 A changes own plant on the version it saw');

select is((select server_version from public.plants), 2::bigint, 'a change raises server_version by one');

select is(
  tests.write(7, 'plants', 'upsert', 2,
              '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "name": "몬스테라 델리시오사"}'),
  'applied', 'AC-01 A changes own plant again on version 2');

select is((select server_version from public.plants), 3::bigint, 'every applied write raises server_version by one');

select is(
  tests.write(8, 'care_events', 'delete', 1,
              '{"id": "30000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "deleted_at": "2000-01-01"}'),
  'applied', 'AC-01 A deletes own care event; the delete sets the tombstone');

select results_eq(
  $$ select deleted_at = now(), server_version from public.care_events $$,
  $$ values (true, 2::bigint) $$,
  'the tombstone carries server time and a new version');

select throws_ok(
  $$ select tests.write(9, 'care_events', 'upsert', null,
                        '{"id": "30000000-0000-4000-8000-0000000000a2", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "plant_id": "10000000-0000-4000-8000-00000000000a",
                          "request_id": "31000000-0000-4000-8000-00000000000a", "kind": "completed",
                          "occurred_at": "2026-12-20 09:00+09"}') $$,
  '23505', null,
  'a care event request_id cannot create a second care event');

select throws_ok(
  $$ delete from public.plants where id = '10000000-0000-4000-8000-00000000000a' $$,
  '42501', 'permission denied for table plants',
  'physical delete is refused even for the owner; deleting means the tombstone');

select throws_ok(
  $$ select tests.write(10, 'plants', 'upsert', 3,
                        '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000b",
                          "name": "몬스테라 델리시오사"}') $$,
  '42501', 'permission denied',
  'A cannot hand own plant over to B');

select throws_ok(
  $$ update public.plants set name = '버전 없이 바꿈' where id = '10000000-0000-4000-8000-00000000000a' $$,
  '42501', 'permission denied for table plants',
  'A cannot skip the version check by writing the table directly');

select is(
  tests.affected($$ update storage.objects set metadata = '{"size": 2048}'
                    where name = '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg' $$),
  1, 'AC-02 A overwrites own photo object');

-- ---------------------------------------------------------------------------------------------
-- B on A's data: refused, and refusals do not reveal whether the row exists (AC-03 to AC-06).
-- Over HTTP the table requests below never run (see the pre-request checks above); the missing
-- table privileges and row level security refuse them again here. sync_write refuses any row
-- whose owner is not the caller before it looks anything up.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000b');

select results_eq(
  $$ select (select count(*) from public.plants where id = '10000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.watering_schedules where id = '20000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.care_events where id = '30000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.growth_records where id = '40000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.growth_photos where id = '50000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from storage.objects
              where name = '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg')::int $$,
  $$ values (0, 0, 0, 0, 0, 0) $$,
  'AC-03/AC-04 B reads none of A''s rows or objects, even knowing their ids');

select throws_ok(
  $$ select tests.write(21, 'plants', 'upsert', 3,
                        '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "name": "B가 바꿈"}') $$,
  '42501', 'permission denied', 'AC-03 B cannot update A''s plant');

select throws_ok(
  $$ select tests.write(22, 'watering_schedules', 'upsert', 1,
                        '{"id": "20000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "interval_days": 1}') $$,
  '42501', 'permission denied', 'AC-03 B cannot update A''s watering schedule');

select throws_ok(
  $$ select tests.write(23, 'care_events', 'upsert', 2,
                        '{"id": "30000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "kind": "skipped"}') $$,
  '42501', 'permission denied', 'AC-03 B cannot update A''s care event');

select throws_ok(
  $$ select tests.write(24, 'growth_records', 'upsert', 1,
                        '{"id": "40000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "memo": "B가 바꿈"}') $$,
  '42501', 'permission denied', 'AC-03 B cannot update A''s growth record');

select throws_ok(
  $$ select tests.write(25, 'growth_photos', 'upsert', 1,
                        '{"id": "50000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "byte_size": 1}') $$,
  '42501', 'permission denied', 'AC-03 B cannot update A''s photo metadata');

select throws_ok(
  $$ select tests.write(26, 'plants', 'delete', 3,
                        '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a"}') $$,
  '42501', 'permission denied', 'AC-03 B cannot delete A''s plant by tombstone');

select throws_ok(
  $$ delete from public.plants where id = '10000000-0000-4000-8000-00000000000a' $$,
  '42501', 'permission denied for table plants',
  'AC-03 B cannot physically delete A''s plant');

select throws_ok(
  $$ insert into storage.objects (bucket_id, name, owner_id)
     values ('growth-photos', '00000000-0000-4000-8000-00000000000a/b-upload.jpg', '00000000-0000-4000-8000-00000000000b') $$,
  '42501', 'new row violates row-level security policy for table "objects"',
  'AC-04 B cannot upload into A''s photo folder');

select is(
  tests.affected($$ update storage.objects set metadata = '{"size": 1}'
                    where name = '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg' $$),
  0, 'AC-04 B cannot overwrite A''s photo object');

-- Storage's single-object delete runs the delete as the caller with this operation set.
select set_config('storage.operation', 'storage.object.delete', true);

select throws_ok(
  $$ delete from storage.objects
      where bucket_id = 'growth-photos'
        and name = '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg' $$,
  '42501', 'permission denied',
  'AC-04 B''s single-object delete of A''s photo is a permission error');

select throws_ok(
  $$ delete from storage.objects
      where bucket_id = 'growth-photos' and name = '00000000-0000-4000-8000-00000000000a/missing.jpg' $$,
  '42501', 'permission denied',
  'AC-04 the same error for a key that does not exist');

-- The many-object delete runs the delete only for keys that exist and reports what it removed.
select set_config('storage.operation', 'storage.object.delete_many', true);

select is(
  tests.affected($$ delete from storage.objects
                    where bucket_id = 'growth-photos'
                      and name = any(array['00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg']) $$),
  0, 'AC-04 B''s many-object delete removes nothing of A''s and reports an empty list, as for a missing key');

select set_config('storage.operation', '', true);

select throws_ok(
  $$ select tests.write(27, 'plants', 'upsert', null,
                        '{"id": "10000000-0000-4000-8000-0000000000a2", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "name": "스투키"}') $$,
  '42501', 'permission denied', 'AC-05 B cannot send A''s queued plant creation');

select throws_ok(
  $$ select tests.write(28, 'care_events', 'upsert', null,
                        '{"id": "30000000-0000-4000-8000-0000000000a3", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "plant_id": "10000000-0000-4000-8000-00000000000a",
                          "request_id": "31000000-0000-4000-8000-0000000000a3", "kind": "completed",
                          "occurred_at": "2026-12-20 09:00+09"}') $$,
  '42501', 'permission denied', 'AC-05 B cannot send A''s queued care event');

select throws_ok(
  $$ select tests.write(29, 'growth_records', 'upsert', 1,
                        '{"id": "40000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "memo": "A 대기열 수정"}') $$,
  '42501', 'permission denied', 'AC-05 B cannot send A''s queued growth record edit');

select throws_ok(
  $$ insert into public.plants (id, user_id, name)
     values ('10000000-0000-4000-8000-00000000000a', '00000000-0000-4000-8000-00000000000a', 'B가 덮어씀')
     on conflict (user_id, id) do update set name = excluded.name $$,
  '42501', 'permission denied for table plants',
  'AC-05 B cannot upsert over A''s plant through the table either');

select throws_ok(
  $$ insert into public.plants (id, user_id, name)
     values ('10000000-0000-4000-8000-0000000000ff', '00000000-0000-4000-8000-00000000000a', 'B가 덮어씀')
     on conflict (user_id, id) do update set name = excluded.name $$,
  '42501', 'permission denied for table plants',
  'AC-05 the same error when the upserted id does not exist');

select throws_ok(
  $$ select tests.write(30, 'watering_schedules', 'upsert', null,
                        '{"id": "20000000-0000-4000-8000-0000000000b1", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "plant_id": "10000000-0000-4000-8000-00000000000a", "interval_days": 3,
                          "next_due_on": "2026-12-23"}') $$,
  '42501', 'permission denied', 'AC-06 B cannot create a schedule whose owner is A');

select throws_ok(
  $$ select tests.write(31, 'growth_photos', 'upsert', null,
                        '{"id": "50000000-0000-4000-8000-0000000000b1", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "record_id": "40000000-0000-4000-8000-00000000000a", "byte_size": 1,
                          "client_added_at": "2026-12-20 09:05+09"}') $$,
  '42501', 'permission denied', 'AC-06 B cannot create photo metadata whose owner is A');

select throws_ok(
  $$ select tests.write(32, 'care_events', 'upsert', null,
                        '{"id": "30000000-0000-4000-8000-0000000000b1", "user_id": "00000000-0000-4000-8000-00000000000b",
                          "plant_id": "10000000-0000-4000-8000-00000000000a",
                          "request_id": "31000000-0000-4000-8000-0000000000b1", "kind": "completed",
                          "occurred_at": "2026-12-20 09:00+09"}') $$,
  '23503', null,
  'AC-06 B cannot attach own event to A''s plant');

select is(
  tests.write(33, 'plants', 'upsert', null,
              '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000b",
                "name": "스투키"}'),
  'applied', 'B may reuse an id A has, so a create never reveals that A''s row exists');

select is(
  tests.write(34, 'care_events', 'upsert', null,
              '{"id": "30000000-0000-4000-8000-0000000000b2", "user_id": "00000000-0000-4000-8000-00000000000b",
                "plant_id": "10000000-0000-4000-8000-00000000000a",
                "request_id": "31000000-0000-4000-8000-00000000000a", "kind": "completed",
                "occurred_at": "2026-12-20 09:00+09"}'),
  'applied', 'request_id is unique per owner, so B''s request never collides with A''s');

select results_eq(
  $$ select user_id, name from public.plants $$,
  $$ values ('00000000-0000-4000-8000-00000000000b'::uuid, '스투키'::text) $$,
  'B sees only own plant');

select results_eq(
  $$ select k, (select array_agg(e->>'user_id') from jsonb_array_elements(v) e)
       from jsonb_each(public.read_own_rows()) as kv(k, v) order by k $$,
  $$ values ('care_completions', null), ('care_events', array['00000000-0000-4000-8000-00000000000b']),
            ('fertilizing_schedules', null), ('growth_photos', null), ('growth_records', null),
            ('plants', array['00000000-0000-4000-8000-00000000000b']),
            ('repotting_schedules', null), ('watering_schedules', null) $$,
  'AC-03 rpc/read_own_rows gives B only B''s rows');

select throws_ok(
  $$ select tests.write(35, 'plants', 'upsert', 1,
                        '{"id": "10000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "name": "스투키"}') $$,
  '42501', 'permission denied',
  'AC-06 B cannot hand own plant over to A');

-- ---------------------------------------------------------------------------------------------
-- Signed out: refused (AC-07).
-- ---------------------------------------------------------------------------------------------

select tests.act_as(null);

select throws_ok($$ select * from public.plants $$, '42501', 'permission denied for table plants',
  'AC-07 signed-out read is refused');

select throws_ok($$ select public.read_own_rows() $$, '42501', 'permission denied for function read_own_rows',
  'AC-07 signed-out rpc/read_own_rows is refused');

select throws_ok(
  $$ insert into public.plants (id, user_id, name)
     values ('10000000-0000-4000-8000-0000000000c1', '00000000-0000-4000-8000-00000000000a', '익명') $$,
  '42501', 'permission denied for table plants',
  'AC-07 signed-out create is refused');

select throws_ok($$ update public.plants set name = '익명' $$, '42501', 'permission denied for table plants',
  'AC-07 signed-out update is refused');

select throws_ok(
  $$ select tests.write(40, 'plants', 'upsert', null,
                        '{"id": "10000000-0000-4000-8000-0000000000c1", "user_id": "00000000-0000-4000-8000-00000000000a",
                          "name": "익명"}') $$,
  '42501', 'permission denied for function sync_write',
  'AC-07 signed-out writes through rpc/sync_write are refused');

select throws_ok($$ delete from public.plants $$, '42501', 'permission denied for table plants',
  'AC-07 signed-out delete is refused');

select is_empty($$ select 1 from storage.objects where bucket_id = 'growth-photos' $$,
  'AC-07 signed-out requests see no photo object');

select throws_ok(
  $$ insert into storage.objects (bucket_id, name)
     values ('growth-photos', '00000000-0000-4000-8000-00000000000a/anon.jpg') $$,
  '42501', 'new row violates row-level security policy for table "objects"',
  'AC-07 signed-out upload is refused');

select set_config('storage.operation', 'storage.object.delete', true);

select throws_ok(
  $$ delete from storage.objects
      where bucket_id = 'growth-photos'
        and name = '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg' $$,
  '42501', 'permission denied',
  'AC-07 signed-out single-object delete is a permission error');

select set_config('storage.operation', '', true);

select is(
  tests.affected($$ delete from storage.objects where bucket_id = 'growth-photos' $$),
  0, 'AC-07 signed-out requests cannot delete photo objects');

-- ---------------------------------------------------------------------------------------------
-- After all refused attempts A's data is exactly what A wrote.
-- ---------------------------------------------------------------------------------------------

reset role;

select results_eq(
  $$ select (select name || '/' || server_version || '/' || (deleted_at is null) from public.plants
              where user_id = '00000000-0000-4000-8000-00000000000a'),
            (select interval_days || '/' || server_version from public.watering_schedules
              where user_id = '00000000-0000-4000-8000-00000000000a'),
            (select kind || '/' || server_version || '/' || (deleted_at is not null) from public.care_events
              where user_id = '00000000-0000-4000-8000-00000000000a'),
            (select memo || '/' || server_version from public.growth_records
              where user_id = '00000000-0000-4000-8000-00000000000a'),
            (select byte_size || '/' || server_version from public.growth_photos
              where user_id = '00000000-0000-4000-8000-00000000000a'),
            (select metadata::text from storage.objects
              where name = '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg') $$,
  $$ values ('몬스테라 델리시오사/3/true', '7/1', 'completed/2/true', '새 잎/1', '1024/1', '{"size": 2048}') $$,
  'A''s rows and photo object are unchanged by B and signed-out attempts');

select tests.act_as('00000000-0000-4000-8000-00000000000a');
select set_config('storage.operation', 'storage.object.delete', true);

select is(
  tests.affected($$ delete from storage.objects
                    where name = '00000000-0000-4000-8000-00000000000a/50000000-0000-4000-8000-00000000000a.jpg' $$),
  1, 'AC-02 A deletes own photo object with a single-object delete');

select set_config('storage.operation', '', true);
reset role;
delete from auth.users where id = '00000000-0000-4000-8000-00000000000a';

select results_eq(
  $$ select (select count(*) from public.plants where user_id = '00000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.watering_schedules where user_id = '00000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.care_events where user_id = '00000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.growth_records where user_id = '00000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.growth_photos where user_id = '00000000-0000-4000-8000-00000000000a')::int,
            (select count(*) from public.plants where user_id = '00000000-0000-4000-8000-00000000000b')::int $$,
  $$ values (0, 0, 0, 0, 0, 1) $$,
  'deleting A''s auth user removes all of A''s rows and leaves B''s');

select * from finish();
rollback;
