-- Immediate account deletion and refusing ended sessions. See docs/withdrawal.md.
--
-- Supabase accepts an access token until its exp (1 hour), even after the session behind it ended
-- (signed out everywhere, account deleted). docs/mvp-service-decision.md TW-1 asks that every
-- request of a deleted account be refused from the first request after the deletion. So every
-- client path checks the token's session against auth.sessions:
--
-- * PostgREST: private.check_request(), which runs before every request, refuses an ended session
--   with HTTP 401 (`account_deleted` or `session_revoked`), whatever the path.
-- * Tables: the owner_select policies refuse it, and so does a write trigger on every table.
--   rpc/sync_write runs as its owner, where policies do not apply, so it checks the session first.
-- * Storage: the growth-photos policies require it, so reads, uploads, deletes and new signed URLs
--   of an ended session find nothing. A signed URL issued before still opens its object until the
--   object is deleted or the URL expires (5 minutes, AB-12 undecided).
--
-- Deleting an account (supabase/functions/delete-account) has two steps:
--
-- 1. rpc/begin_withdrawal, with the account's own, freshly signed-in session (re-authentication):
--    one transaction marks the account withdrawn, notes the ids of its sessions, ends them all and
--    bans new sign-ins. From its commit on, every request and every token refresh of the account
--    is refused, from every device, although nothing has been deleted yet (TW-1, TW-2).
-- 2. With the service key: the photo objects through the Storage API, then the records
--    (rpc/finish_withdrawal, which refuses while an object of the account is left), then the auth
--    user (TW-4). If a step fails, the account stays withdrawn and refused until a retry finishes it.
--
-- A device that comes back with an ended session cannot tell a deleted account from one signed
-- out elsewhere by the refresh error alone. rpc/session_withdrawn answers whether a session id
-- was live when its account was deleted; only a device that held that session's token knows the
-- id. Those ids carry no user id and stay after the account is gone (retention: docs/withdrawal.md).

create table private.withdrawals (
  user_id uuid primary key references auth.users (id) on delete cascade,
  started_at timestamptz not null default now()
);

create table private.withdrawn_sessions (
  session_id uuid primary key,
  withdrawn_at timestamptz not null default now()
);

revoke all on table private.withdrawals, private.withdrawn_sessions from public, anon, authenticated, service_role;

-- Where the caller's token stands: 'none' (no user: anon, service), 'live', 'revoked' (its session
-- ended or the token names none) or 'deleted' (its account is withdrawn or being withdrawn).
create function private.session_state() returns text
language sql
stable
security definer
set search_path = ''
as $$
  select case
    when auth.uid() is null then 'none'
    when exists (select from private.withdrawals w where w.user_id = auth.uid())
      or exists (select from private.withdrawn_sessions w
                  where w.session_id = nullif(auth.jwt() ->> 'session_id', '')::uuid) then 'deleted'
    when exists (select from auth.sessions s
                  where s.id = nullif(auth.jwt() ->> 'session_id', '')::uuid
                    and s.user_id = auth.uid()
                    and (s.not_after is null or s.not_after > now())) then 'live'
    else 'revoked'
  end
$$;

create function private.session_ok() returns boolean
language sql
stable
set search_path = ''
as $$
  select private.session_state() = 'live'
$$;

revoke all on function private.session_state(), private.session_ok() from public;
grant execute on function private.session_state(), private.session_ok() to authenticated;

-- Raises the refusal for an ended session; a live session or no user passes.
create function private.refuse_ended_session() returns void
language plpgsql
stable
set search_path = ''
as $$
declare
  state text := private.session_state();
begin
  if state = 'deleted' then
    raise sqlstate 'PT401' using message = 'account_deleted', hint = 'This account was deleted.';
  elsif state = 'revoked' then
    raise sqlstate 'PT401' using message = 'session_revoked', hint = 'Sign in again.';
  end if;
end;
$$;

revoke all on function private.refuse_ended_session() from public;
grant execute on function private.refuse_ended_session() to authenticated;

-- The session check comes first, so a device whose account was deleted learns it from any request.
create or replace function private.check_request() returns void
language plpgsql
set search_path = ''
as $$
begin
  if current_user = 'authenticated' then
    perform private.refuse_ended_session();
  end if;
  if current_user in ('anon', 'authenticated')
     and coalesce(current_setting('request.method', true), '') <> 'OPTIONS'
     and coalesce(current_setting('request.path', true), '') not like '/rpc/%' then
    raise exception 'permission denied'
      using errcode = '42501',
            hint = 'Write with rpc/sync_write and read with rpc/read_own_rows.';
  end if;
end;
$$;

-- rpc/sync_write writes as its owner, so the policies below do not see its writes. A row written
-- with a user's claims needs that user's live session.
create function private.check_writer_session() returns trigger
language plpgsql
set search_path = ''
as $$
begin
  perform private.refuse_ended_session();
  return new;
end;
$$;

revoke all on function private.check_writer_session() from public;

-- rpc/sync_write also answers without writing (a conflict, a resent request) with rows from the
-- server, so the write trigger alone would not stop an ended session. The function moves to
-- private unchanged, and public.sync_write checks the session before it runs.
alter function public.sync_write(uuid, text, text, bigint, jsonb, jsonb) set schema private;
revoke all on function private.sync_write(uuid, text, text, bigint, jsonb, jsonb) from public, anon, authenticated;

create function public.sync_write(
  request_id uuid,
  table_name text,
  op text,
  base_version bigint,
  row_data jsonb,
  children jsonb default null
) returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
begin
  perform private.refuse_ended_session();
  return private.sync_write(request_id, table_name, op, base_version, row_data, children);
end;
$$;

revoke all on function public.sync_write(uuid, text, text, bigint, jsonb, jsonb) from public, anon;
grant execute on function public.sync_write(uuid, text, text, bigint, jsonb, jsonb) to authenticated;

do $$
declare
  t text;
begin
  foreach t in array array['plants', 'watering_schedules', 'care_events', 'growth_records', 'growth_photos'] loop
    execute format('drop policy owner_select on public.%I', t);
    execute format(
      'create policy owner_select on public.%I for select to authenticated '
      'using ((select auth.uid()) = user_id and (select private.session_ok()))', t);
    execute format(
      'create trigger check_writer_session before insert or update on public.%I '
      'for each row execute function private.check_writer_session()', t);
  end loop;
end;
$$;

drop policy growth_photos_owner_select on storage.objects;
drop policy growth_photos_owner_insert on storage.objects;
drop policy growth_photos_owner_update on storage.objects;
drop policy growth_photos_owner_delete on storage.objects;

create policy growth_photos_owner_select on storage.objects for select to authenticated
  using (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text
         and (select private.session_ok()));

create policy growth_photos_owner_insert on storage.objects for insert to authenticated
  with check (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text
              and (select private.session_ok()));

create policy growth_photos_owner_update on storage.objects for update to authenticated
  using (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text
         and (select private.session_ok()))
  with check (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text
              and (select private.session_ok()));

create policy growth_photos_owner_delete on storage.objects for delete to authenticated
  using (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text
         and (select private.session_ok()));

-- Step 1, called by the account itself. Re-authentication: the caller's session must have been
-- signed in within the last 5 minutes (a refreshed old session keeps its first sign-in time).
create function public.begin_withdrawal() returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := auth.uid();
  signed_in timestamptz;
begin
  perform private.refuse_ended_session();
  if uid is null then
    raise exception 'permission denied' using errcode = '42501';
  end if;
  select s.created_at into signed_in
    from auth.sessions s
   where s.id = nullif(auth.jwt() ->> 'session_id', '')::uuid;
  if signed_in is null or signed_in < now() - interval '5 minutes' then
    raise sqlstate 'PT403'
      using message = 'reauthentication_required', hint = 'Sign in again and delete within 5 minutes.';
  end if;

  insert into private.withdrawals (user_id) values (uid) on conflict do nothing;
  insert into private.withdrawn_sessions (session_id)
    select s.id from auth.sessions s where s.user_id = uid
    on conflict do nothing;
  -- Sign-ins with a password or Google token would start a new session until the user is gone.
  update auth.users set banned_until = now() + interval '100 years' where id = uid;
  -- Ends every session; their refresh tokens go with them (on delete cascade).
  delete from auth.sessions where user_id = uid;
  return jsonb_build_object('user_id', uid);
end;
$$;

revoke all on function public.begin_withdrawal() from public, anon;
grant execute on function public.begin_withdrawal() to authenticated;

-- Whether session [session_id] was live when its account was deleted. Anyone may ask: the id is
-- random and only the device that held the session's token knows it.
create function public.session_withdrawn(session_id uuid) returns boolean
language sql
stable
security definer
set search_path = ''
as $$
  select exists (select from private.withdrawn_sessions w where w.session_id = session_withdrawn.session_id)
$$;

revoke all on function public.session_withdrawn(uuid) from public;
grant execute on function public.session_withdrawn(uuid) to anon, authenticated;

-- Step 2 helpers, for the service key only (supabase/functions/delete-account).

-- Accounts whose withdrawal is not finished, oldest first.
create function public.pending_withdrawals() returns jsonb
language sql
stable
security definer
set search_path = ''
as $$
  select coalesce(jsonb_agg(w.user_id order by w.started_at), '[]') from private.withdrawals w
$$;

-- The photo objects of an account being withdrawn: its folder in growth-photos and anything it owns.
create function public.withdrawal_objects(target uuid) returns jsonb
language sql
stable
security definer
set search_path = ''
as $$
  select coalesce(jsonb_agg(o.name order by o.name), '[]')
    from storage.objects o
   where o.bucket_id = 'growth-photos'
     and (starts_with(o.name, target::text || '/') or o.owner = target or o.owner_id = target::text)
     and exists (select from private.withdrawals w where w.user_id = target)
$$;

-- Deletes the records of an account being withdrawn, once no photo object of it is left in any
-- bucket (TW-4: photos first). Sessions that appeared since step 1 are noted as withdrawn too.
create function public.finish_withdrawal(target uuid) returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
begin
  if not exists (select from private.withdrawals w where w.user_id = target) then
    raise exception 'no withdrawal under way for this account' using errcode = '22023';
  end if;
  if exists (select from storage.objects o
              where starts_with(o.name, target::text || '/') or o.owner = target or o.owner_id = target::text) then
    raise exception 'photo objects of this account are left; delete them first' using errcode = '55000';
  end if;
  insert into private.withdrawn_sessions (session_id)
    select s.id from auth.sessions s where s.user_id = target
    on conflict do nothing;
  delete from auth.sessions where user_id = target;
  delete from public.growth_photos where user_id = target;
  delete from public.growth_records where user_id = target;
  delete from public.care_events where user_id = target;
  delete from public.watering_schedules where user_id = target;
  delete from public.plants where user_id = target;
  delete from private.sync_requests where user_id = target;
  return jsonb_build_object('user_id', target, 'status', 'records_deleted');
end;
$$;

revoke all on function public.pending_withdrawals(), public.withdrawal_objects(uuid), public.finish_withdrawal(uuid)
  from public, anon, authenticated;
grant execute on function public.pending_withdrawals(), public.withdrawal_objects(uuid), public.finish_withdrawal(uuid)
  to service_role;
