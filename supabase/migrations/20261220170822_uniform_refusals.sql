-- Refusals that look the same whether or not the target exists. See docs/supabase-local.md.
--
-- Row level security filters rows. A REST read or update that names another account's row
-- matches nothing, and PostgREST answers 200 with an empty list. docs/account-data-boundary.md
-- section 5 asks for a permission error that does not tell whether the target exists. An answer
-- is independent of the target only if it is decided before the target is looked up, so:
--
-- * Clients reach the tables with POST only: create, or upsert on (user_id, id). A POST that
--   names another owner fails the insert check before any existing row is consulted.
-- * Every other table request from a client (GET, HEAD, PATCH, PUT, DELETE) is refused before it
--   runs, whatever it names, the owner's too. Clients read through rpc/read_own_rows, which
--   takes no id.
-- * Storage's single-object delete is made to refuse a foreign and a missing key alike.
--
-- Row level security still decides which rows any request can touch.

-- PostgREST runs this before every request, as the request's role, so every API role needs to
-- be able to call it. service_role (server-side jobs) is not limited.
create function private.check_request() returns void
language plpgsql
set search_path = ''
as $$
begin
  if current_user in ('anon', 'authenticated')
     and coalesce(current_setting('request.method', true), '') not in ('POST', 'OPTIONS')
     and coalesce(current_setting('request.path', true), '') not like '/rpc/%' then
    raise exception 'permission denied'
      using errcode = '42501',
            hint = 'Write tables with POST and read with rpc/read_own_rows.';
  end if;
end;
$$;

revoke all on function private.check_request() from public;
grant usage on schema private to anon, authenticated, service_role;
grant execute on function private.check_request() to anon, authenticated, service_role;

alter role authenticator set pgrst.db_pre_request = 'private.check_request';
notify pgrst, 'reload config';

-- The client read path: every row the caller owns, tombstones included, one array per table.
-- ponytail: whole snapshot; add a since-cursor when incremental pull needs one.
create function public.read_own_rows() returns jsonb
language sql
stable
set search_path = ''
as $$
  select jsonb_build_object(
    'plants', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.plants t
                where t.user_id = (select auth.uid())),
    'watering_schedules', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.watering_schedules t
                            where t.user_id = (select auth.uid())),
    'care_events', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.care_events t
                     where t.user_id = (select auth.uid())),
    'growth_records', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.growth_records t
                        where t.user_id = (select auth.uid())),
    'growth_photos', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.growth_photos t
                       where t.user_id = (select auth.uid()))
  );
$$;

revoke all on function public.read_own_rows() from public, anon;
grant execute on function public.read_own_rows() to authenticated;

-- Storage's single-object delete first tries the delete as the caller, which removes nothing for
-- another account's object and for a missing key alike. It then looks the key up without row
-- level security and answers "Access denied" or "Object not found", telling the two apart.
-- Refusing the empty attempt gives both the same error.
--
-- The many-object delete (prefixes) is left alone: it tries only keys that exist and answers
-- with the list it removed, so a foreign key and a missing key both come back as an empty list.
-- Refusing its empty attempt would happen for the foreign key only and give the difference away.
create function private.refuse_empty_single_delete() returns trigger
language plpgsql
set search_path = ''
as $$
begin
  if current_user in ('anon', 'authenticated')
     and storage.operation() = 'storage.object.delete'
     and not exists (select from removed) then
    raise exception 'permission denied' using errcode = '42501';
  end if;
  return null;
end;
$$;

revoke all on function private.refuse_empty_single_delete() from public;

create trigger refuse_empty_single_delete after delete on storage.objects
  referencing old table as removed
  for each statement execute function private.refuse_empty_single_delete();
