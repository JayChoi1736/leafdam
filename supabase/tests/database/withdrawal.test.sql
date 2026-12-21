-- Ended sessions and immediate account deletion (docs/withdrawal.md, supabase/migrations/*_withdrawal.sql).
--
-- A is signed in on devices X and Y; B is the bystander. A session whose row left auth.sessions
-- (signed out elsewhere) is refused as session_revoked; once A starts its deletion, every session
-- of A is refused as account_deleted on every path, before anything is deleted (TW-1, TW-3).
-- Deletion needs a recent sign-in, ends every session of A and bans new sign-ins (TW-2); records go
-- only after no photo object of A is left (TW-4). HTTP paths (Storage API, Auth refresh, the Edge
-- Function) are in scripts/supabase_withdrawal_e2e.py.
begin;
create extension if not exists pgtap with schema extensions;
select plan(56);

create schema tests;
grant usage on schema tests to anon, authenticated, service_role;

create function tests.as_session(uid uuid, sid uuid) returns void language plpgsql as $$
begin
  perform set_config('role', 'authenticated', true);
  perform set_config('request.jwt.claims', json_build_object('sub', uid, 'role', 'authenticated', 'session_id', sid)::text, true);
end;
$$;

create function tests.as_role(name text) returns void language plpgsql as $$
begin
  perform set_config('role', name, true);
  perform set_config('request.jwt.claims', json_build_object('role', name)::text, true);
end;
$$;

-- What PostgREST runs before a request to path.
create function tests.request(path text) returns void language plpgsql as $$
begin
  perform set_config('request.method', 'POST', true);
  perform set_config('request.path', path, true);
  perform private.check_request();
end;
$$;

create function tests.affected(statement text) returns integer language plpgsql as $$
declare
  n integer;
begin
  execute statement;
  get diagnostics n = row_count;
  return n;
end;
$$;

-- One rpc/sync_write with request id eeeeeeee-...-<n>; returns the status.
create function tests.write(n int, table_name text, row_data jsonb) returns text language sql as $$
  select public.sync_write(('eeeeeeee-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid, table_name, 'upsert', null, row_data) ->> 'status'
$$;

create function tests.plants_seen() returns integer language sql as $$
  select jsonb_array_length(public.read_own_rows() -> 'plants')
$$;

grant execute on all functions in schema tests to anon, authenticated, service_role;

-- A: 0a, devices X (a1) and Y (a2), and an old sign-in O (a3); B: 0b with session b1.
insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-00000000000a', 'a@leafdam.test', 'authenticated', 'authenticated'),
  ('00000000-0000-4000-8000-00000000000b', 'b@leafdam.test', 'authenticated', 'authenticated');
insert into auth.sessions (id, user_id, created_at) values
  ('5e550000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000a', now()),
  ('5e550000-0000-4000-8000-0000000000a2', '00000000-0000-4000-8000-00000000000a', now()),
  ('5e550000-0000-4000-8000-0000000000a3', '00000000-0000-4000-8000-00000000000a', now() - interval '10 minutes'),
  ('5e550000-0000-4000-8000-0000000000b1', '00000000-0000-4000-8000-00000000000b', now());
select set_config('storage.allow_delete_query', 'true', true);
insert into storage.objects (bucket_id, name, owner_id) values
  ('growth-photos', '00000000-0000-4000-8000-00000000000a/e5000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000a'),
  ('growth-photos', '00000000-0000-4000-8000-00000000000b/e5000000-0000-4000-8000-0000000000b1', '00000000-0000-4000-8000-00000000000b');

-- ---------------------------------------------------------------------------------------------
-- Structure: every table and photo policy checks the session.
-- ---------------------------------------------------------------------------------------------

select is_empty(
  $$ select c.relname from pg_class c join pg_namespace n on n.oid = c.relnamespace
      where n.nspname = 'public' and c.relkind = 'r'
        and not exists (select from pg_policy p where p.polrelid = c.oid and p.polname = 'owner_select'
                         and pg_get_expr(p.polqual, p.polrelid) like '%session_ok()%') $$,
  'every public table reads only with a live session (owner_select)');

select is_empty(
  $$ select c.relname from pg_class c join pg_namespace n on n.oid = c.relnamespace
      where n.nspname = 'public' and c.relkind = 'r'
        and not exists (select from pg_trigger t where t.tgrelid = c.oid and t.tgname = 'check_writer_session') $$,
  'every public table refuses writes with an ended session (check_writer_session)');

select is_empty(
  $$ select p.polname from pg_policy p
      where p.polrelid = 'storage.objects'::regclass and p.polname like 'growth_photos_owner_%'
        and coalesce(pg_get_expr(p.polqual, p.polrelid), '') || coalesce(pg_get_expr(p.polwithcheck, p.polrelid), '')
            not like '%session_ok()%' $$,
  'every growth-photos policy needs a live session');

select is(
  array[has_function_privilege('anon', 'public.begin_withdrawal()', 'execute'),
        has_function_privilege('authenticated', 'public.begin_withdrawal()', 'execute'),
        has_function_privilege('anon', 'public.session_withdrawn(uuid)', 'execute')],
  array[false, true, true], 'only signed-in users start a deletion; anyone may ask session_withdrawn');

select is(
  array[has_function_privilege('authenticated', 'public.finish_withdrawal(uuid)', 'execute'),
        has_function_privilege('authenticated', 'public.withdrawal_objects(uuid)', 'execute'),
        has_function_privilege('authenticated', 'public.pending_withdrawals()', 'execute'),
        has_function_privilege('service_role', 'public.finish_withdrawal(uuid)', 'execute')],
  array[false, false, false, true], 'the deletion steps after the first are for the service key only');

-- ---------------------------------------------------------------------------------------------
-- A live session works; Y writes A's records.
-- ---------------------------------------------------------------------------------------------

select tests.as_session('00000000-0000-4000-8000-00000000000a', '5e550000-0000-4000-8000-0000000000a2');

select lives_ok($$ select tests.request('/rpc/read_own_rows') $$, 'a live session passes the request check');
select is(tests.write(1, 'plants', '{"id": "e1000000-0000-4000-8000-0000000000a1",
  "user_id": "00000000-0000-4000-8000-00000000000a", "name": "몬스테라"}'), 'applied', 'Y writes A''s plant');
select is(tests.write(2, 'growth_records', '{"id": "e4000000-0000-4000-8000-0000000000a1",
  "user_id": "00000000-0000-4000-8000-00000000000a", "plant_id": "e1000000-0000-4000-8000-0000000000a1",
  "record_date": "2026-12-21", "client_created_at": "2026-12-21 09:00+09"}'), 'applied', 'Y writes A''s growth record');
select is(tests.write(3, 'growth_photos', '{"id": "e5000000-0000-4000-8000-0000000000a1",
  "user_id": "00000000-0000-4000-8000-00000000000a", "record_id": "e4000000-0000-4000-8000-0000000000a1",
  "byte_size": 4, "client_added_at": "2026-12-21 09:00+09", "upload_state": "uploaded",
  "object_path": "00000000-0000-4000-8000-00000000000a/e5000000-0000-4000-8000-0000000000a1"}'), 'applied',
  'Y writes A''s photo metadata');
select is(tests.plants_seen(), 1, 'Y reads A''s plant');
select is((select count(*)::int from storage.objects where bucket_id = 'growth-photos'), 1, 'Y sees A''s photo object');

select tests.as_session('00000000-0000-4000-8000-00000000000b', '5e550000-0000-4000-8000-0000000000b1');
select is(tests.write(1, 'plants', '{"id": "e1000000-0000-4000-8000-0000000000b1",
  "user_id": "00000000-0000-4000-8000-00000000000b", "name": "고무나무"}'), 'applied', 'B writes its plant');

-- ---------------------------------------------------------------------------------------------
-- A session that ended without a deletion (signed out on every device) is session_revoked.
-- ---------------------------------------------------------------------------------------------

select tests.as_session('00000000-0000-4000-8000-00000000000b', '5e550000-0000-4000-8000-0000000000b9');

select throws_ok($$ select tests.request('/rpc/read_own_rows') $$, 'PT401', 'session_revoked',
  'an ended session is refused before any request runs (HTTP 401 session_revoked)');
select throws_ok($$ select tests.request('/plants') $$, 'PT401', 'session_revoked',
  'the session check comes before the table path refusal');
select is(tests.plants_seen(), 0, 'owner_select shows an ended session nothing');
select throws_ok(
  $$ select tests.write(2, 'plants', '{"id": "e1000000-0000-4000-8000-0000000000b2", "user_id": "00000000-0000-4000-8000-00000000000b", "name": "x"}') $$,
  'PT401', 'session_revoked', 'rpc/sync_write refuses an ended session');
select throws_ok(
  $$ select tests.write(1, 'plants', '{"id": "e1000000-0000-4000-8000-0000000000b1", "user_id": "00000000-0000-4000-8000-00000000000b", "name": "고무나무"}') $$,
  'PT401', 'session_revoked', 'even a resend, which writes nothing and returns the stored answer');
select is((select count(*)::int from storage.objects where bucket_id = 'growth-photos'), 0, 'an ended session sees no photo object');
select tests.as_session('00000000-0000-4000-8000-00000000000b', null);
select throws_ok($$ select tests.request('/rpc/read_own_rows') $$, 'PT401', 'session_revoked',
  'a token naming no session is refused');

-- ---------------------------------------------------------------------------------------------
-- Starting the deletion needs a recent sign-in.
-- ---------------------------------------------------------------------------------------------

select tests.as_session('00000000-0000-4000-8000-00000000000a', '5e550000-0000-4000-8000-0000000000a3');
select throws_ok($$ select public.begin_withdrawal() $$, 'PT403', 'reauthentication_required',
  'a session signed in 10 minutes ago cannot delete the account (HTTP 403)');
select is(tests.plants_seen(), 1, 'nothing changed: A still reads its plant');

-- X signed in just now (re-authentication) and deletes A.
select tests.as_session('00000000-0000-4000-8000-00000000000a', '5e550000-0000-4000-8000-0000000000a1');
select is(public.begin_withdrawal(), '{"user_id": "00000000-0000-4000-8000-00000000000a"}'::jsonb,
  'X starts the deletion of A');

reset role;
select is((select count(*)::int from auth.sessions where user_id = '00000000-0000-4000-8000-00000000000a'), 0,
  'TW-2 every session of A ended, so no refresh token of A works');
select is((select count(*)::int from auth.sessions where user_id = '00000000-0000-4000-8000-00000000000b'), 1,
  'B''s session stays');
select ok((select banned_until > now() + interval '50 years' from auth.users where id = '00000000-0000-4000-8000-00000000000a'),
  'TW-2 A cannot sign in again while the deletion runs');
select results_eq($$ select session_id::text from private.withdrawn_sessions order by 1 $$,
  $$ values ('5e550000-0000-4000-8000-0000000000a1'), ('5e550000-0000-4000-8000-0000000000a2'), ('5e550000-0000-4000-8000-0000000000a3') $$,
  'the ids of A''s three sessions are kept as withdrawn');
select is((select count(*)::int from public.plants where user_id = '00000000-0000-4000-8000-00000000000a'), 1,
  'nothing is deleted yet: A''s plant is still on the server');

-- ---------------------------------------------------------------------------------------------
-- TW-1: from the commit on, Y's token is refused on every path as account_deleted.
-- ---------------------------------------------------------------------------------------------

select tests.as_session('00000000-0000-4000-8000-00000000000a', '5e550000-0000-4000-8000-0000000000a2');
select throws_ok($$ select tests.request('/rpc/read_own_rows') $$, 'PT401', 'account_deleted',
  'TW-1 Y''s first request is refused (HTTP 401 account_deleted)');
select is(tests.plants_seen(), 0, 'TW-1 owner_select shows Y nothing');
select throws_ok(
  $$ select tests.write(9, 'plants', '{"id": "e1000000-0000-4000-8000-0000000000a9", "user_id": "00000000-0000-4000-8000-00000000000a", "name": "늦게 보낸 식물"}') $$,
  'PT401', 'account_deleted', 'TW-3 Y''s unsent create is refused');
select is((select count(*)::int from storage.objects where bucket_id = 'growth-photos'), 0, 'TW-1 Y sees no photo object, so Storage signs no URL');
select throws_ok(
  $$ insert into storage.objects (bucket_id, name, owner_id)
     values ('growth-photos', '00000000-0000-4000-8000-00000000000a/e5000000-0000-4000-8000-0000000000a9', '00000000-0000-4000-8000-00000000000a') $$,
  '42501', null, 'TW-1 Y cannot upload a photo');
select is(tests.affected($$ delete from storage.objects where bucket_id = 'growth-photos' $$), 0,
  'TW-1 Y cannot delete a photo object');
select throws_ok($$ select public.begin_withdrawal() $$, 'PT401', 'account_deleted', 'Y cannot start the deletion again');

-- A session that appeared after the start (a sign-in racing the ban) is refused the same way.
reset role;
insert into auth.sessions (id, user_id, created_at) values ('5e550000-0000-4000-8000-0000000000a4', '00000000-0000-4000-8000-00000000000a', now());
select tests.as_session('00000000-0000-4000-8000-00000000000a', '5e550000-0000-4000-8000-0000000000a4');
select throws_ok($$ select tests.request('/rpc/read_own_rows') $$, 'PT401', 'account_deleted',
  'a session of A that appeared after the start is refused too');

-- A device with an ended session asks, without a session, whether its account was deleted.
select tests.as_role('anon');
select is(public.session_withdrawn('5e550000-0000-4000-8000-0000000000a2'), true, 'TW-2 session_withdrawn: Y''s session was A''s when A was deleted');
select is(public.session_withdrawn('5e550000-0000-4000-8000-0000000000b1'), false, 'session_withdrawn: B''s live session was not');
select is(public.session_withdrawn('5e550000-0000-4000-8000-0000000000b9'), false, 'session_withdrawn: a session signed out without a deletion was not');
select throws_ok($$ select public.begin_withdrawal() $$, '42501', null, 'signed-out requests cannot start a deletion');
select throws_ok($$ select public.pending_withdrawals() $$, '42501', null, 'signed-out requests cannot list deletions');

select tests.as_session('00000000-0000-4000-8000-00000000000b', '5e550000-0000-4000-8000-0000000000b1');
select throws_ok($$ select public.finish_withdrawal('00000000-0000-4000-8000-00000000000a') $$, '42501', null,
  'B cannot finish A''s deletion');
select is(tests.plants_seen(), 1, 'B still reads its own plant');

-- ---------------------------------------------------------------------------------------------
-- TW-4: photos first. The service key lists A's objects; records wait until none is left.
-- ---------------------------------------------------------------------------------------------

select tests.as_role('service_role');
select is(public.pending_withdrawals(), '["00000000-0000-4000-8000-00000000000a"]'::jsonb, 'the deletion of A waits');
select is(public.withdrawal_objects('00000000-0000-4000-8000-00000000000a'),
  '["00000000-0000-4000-8000-00000000000a/e5000000-0000-4000-8000-0000000000a1"]'::jsonb,
  'A''s photo object is listed for deletion');
select is(public.withdrawal_objects('00000000-0000-4000-8000-00000000000b'), '[]'::jsonb,
  'an account not being deleted has nothing listed');
select throws_ok($$ select public.finish_withdrawal('00000000-0000-4000-8000-00000000000a') $$, '55000', null,
  'TW-4 records are not deleted while A''s photo object is left');
select throws_ok($$ select public.finish_withdrawal('00000000-0000-4000-8000-00000000000b') $$, '22023', null,
  'an account not being deleted cannot be finished');

reset role;
select is((select count(*)::int from public.plants where user_id = '00000000-0000-4000-8000-00000000000a'), 1,
  'TW-4 A''s records are still there after the refused step');
-- The Edge Function deletes the object through the Storage API; here the row stands for it.
delete from storage.objects where name like '00000000-0000-4000-8000-00000000000a/%';
select tests.as_role('service_role');
select is(public.finish_withdrawal('00000000-0000-4000-8000-00000000000a') ->> 'status', 'records_deleted',
  'with the photo gone, A''s records are deleted');

reset role;
select is(
  (select count(*)::int from (
     select user_id from public.plants union all select user_id from public.watering_schedules
     union all select user_id from public.care_events union all select user_id from public.growth_records
     union all select user_id from public.growth_photos union all select user_id from private.sync_requests) r
    where r.user_id = '00000000-0000-4000-8000-00000000000a'),
  0, 'no record or request record of A is left');
select is((select count(*)::int from public.plants where user_id = '00000000-0000-4000-8000-00000000000b'), 1,
  'B''s plant stays');
select is((select count(*)::int from auth.sessions where user_id = '00000000-0000-4000-8000-00000000000a'), 0,
  'the session that appeared after the start ended too');

-- Last, the auth user (the Edge Function calls the Auth admin API).
delete from auth.users where id = '00000000-0000-4000-8000-00000000000a';
select is((select count(*)::int from private.withdrawals), 0, 'the deletion is no longer waiting once the user is gone');
select tests.as_role('anon');
select is(public.session_withdrawn('5e550000-0000-4000-8000-0000000000a2'), true,
  'session_withdrawn still answers for Y after A is gone');
select tests.as_session('00000000-0000-4000-8000-00000000000a', '5e550000-0000-4000-8000-0000000000a2');
select throws_ok(
  $$ select tests.write(10, 'plants', '{"id": "e1000000-0000-4000-8000-0000000000a9", "user_id": "00000000-0000-4000-8000-00000000000a", "name": "늦게 보낸 식물"}') $$,
  'PT401', 'account_deleted', 'TW-3 Y''s create sent after A is gone is refused');
reset role;
select is((select count(*)::int from public.plants where user_id = '00000000-0000-4000-8000-00000000000a'), 0,
  'TW-3 no record of A came back');

select * from finish();
rollback;
