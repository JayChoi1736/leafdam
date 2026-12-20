-- Version-checked, idempotent writes. See docs/supabase-local.md ("버전 비교 쓰기").
--
-- Clients write rows only through rpc/sync_write:
--   request_id    idempotency key of this change, made on the device and reused on every resend
--   table_name    one of the five synced tables
--   op            'upsert' (create, change, or bring back a tombstoned row) or 'delete' (tombstone)
--   base_version  the server_version the device last saw; null for a row the server never had
--   row_data      the row as JSON: id, user_id and the columns to write
-- It answers
--   {"status": "applied",  "server_version": n, "row": {...}}  written; the row as stored
--   {"status": "conflict", "server_version": n, "row": {...}}  nothing written; the server's
--                                                              row and version it was judged
--                                                              against, both null if the row
--                                                              does not exist
--
-- A write applies only when base_version equals the row's current server_version, or is null and
-- the row does not exist. Every applied write, a delete too, raises the version by one, so a write
-- based on an older version is a conflict, also when the row was tombstoned in between (SYNC-06,
-- SYNC-07, SYNC-08). Nothing is merged automatically: the device shows the conflict (CF-1, CF-2)
-- and writes again with the version it got back.
--
-- Every answer, applied or conflict, is recorded under (user_id, request_id) in the same
-- transaction. The same request sent again gets the recorded answer and writes nothing, even if
-- the row has moved on since (SYNC-03, SYNC-04): an applied write is not judged a conflict, and a
-- conflict comes back with the row and version it was judged against, not the latest ones. A
-- request_id already used for a different write is refused, so the write a device makes after
-- resolving a conflict is a new change with a new request_id. A refused request (an error) has
-- written nothing and is not recorded; sent again, it is judged again.

create table private.sync_requests (
  user_id uuid not null references auth.users (id) on delete cascade,
  request_id uuid not null,
  request jsonb not null,
  answer jsonb not null,
  created_at timestamptz not null default now(),
  primary key (user_id, request_id)
);

-- ponytail: kept until the account is deleted; prune by created_at once D-3 sets a retention.
alter table private.sync_requests enable row level security;
revoke all on table private.sync_requests from public, anon, authenticated;

-- Runs as its owner so clients need no write privilege on the tables. Every statement is
-- therefore scoped to the caller's user_id by hand; row level security does not apply here.
create function public.sync_write(
  request_id uuid,
  table_name text,
  op text,
  base_version bigint,
  row_data jsonb
) returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := auth.uid();
  rel regclass;
  row_id uuid;
  this_request jsonb;
  prior record;
  current_row jsonb;
  written jsonb;
  answer jsonb;
  cols text;
  vals text;
  sets text;
  unknown text;
begin
  -- The owner is checked before anything is looked up, so the refusal is the same whether or not
  -- the target exists (docs/account-data-boundary.md section 5).
  if uid is null or (row_data ->> 'user_id')::uuid is distinct from uid then
    raise exception 'permission denied' using errcode = '42501';
  end if;

  if sync_write.request_id is null then
    raise exception 'request_id is required' using errcode = '22023';
  end if;
  if table_name is null
     or table_name not in ('plants', 'watering_schedules', 'care_events', 'growth_records', 'growth_photos') then
    raise exception 'unknown table: %', table_name using errcode = '22023';
  end if;
  if op is null or op not in ('upsert', 'delete') then
    raise exception 'op must be upsert or delete' using errcode = '22023';
  end if;
  if op = 'delete' and base_version is null then
    raise exception 'a delete needs the base_version of the row it deletes' using errcode = '22023';
  end if;
  if op = 'upsert' and row_data ? 'deleted_at' and jsonb_typeof(row_data -> 'deleted_at') <> 'null' then
    raise exception 'an upsert writes a live row; delete with op delete' using errcode = '22023';
  end if;
  row_id := (row_data ->> 'id')::uuid;
  if row_id is null then
    raise exception 'row_data.id is required' using errcode = '22023';
  end if;

  rel := format('public.%I', table_name)::regclass;

  select string_agg(k, ', ' order by k) into unknown
    from jsonb_object_keys(row_data) k
   where not exists (select from pg_catalog.pg_attribute a
                      where a.attrelid = rel and a.attname = k and a.attnum > 0 and not a.attisdropped);
  if unknown is not null then
    raise exception 'unknown column(s) for %: %', table_name, unknown using errcode = '22023';
  end if;

  this_request := jsonb_build_object('table_name', table_name, 'op', op,
                                     'base_version', base_version, 'row_data', row_data);

  -- A resend racing the original waits here for its answer instead of writing twice.
  perform pg_catalog.pg_advisory_xact_lock(
    pg_catalog.hashtextextended('sync_write/' || uid::text || '/' || sync_write.request_id::text, 0));

  select r.request, r.answer into prior
    from private.sync_requests r
   where r.user_id = uid and r.request_id = sync_write.request_id;
  if found then
    if prior.request is distinct from this_request then
      raise exception 'request_id was already used for a different write' using errcode = '22023';
    end if;
    return prior.answer;
  end if;

  execute format('select to_jsonb(t) from %s t where t.user_id = $1 and t.id = $2 for update', rel)
    into current_row using uid, row_id;

  if (base_version is null and current_row is not null)
     or (base_version is not null
         and (current_row is null or (current_row ->> 'server_version')::bigint <> base_version)) then
    answer := jsonb_build_object('status', 'conflict', 'server_version', current_row -> 'server_version',
                                 'row', current_row);
  else
    -- Domain columns the request sends. Server columns in row_data are ignored: the trigger
    -- private.stamp_server_columns sets them.
    select string_agg(format('%I', a.attname), ', ' order by a.attnum),
           string_agg(format('r.%I', a.attname), ', ' order by a.attnum),
           string_agg(format('%1$I = r.%1$I', a.attname), ', ' order by a.attnum)
      into cols, vals, sets
      from pg_catalog.pg_attribute a
     where a.attrelid = rel and a.attnum > 0 and not a.attisdropped
       and a.attname not in ('id', 'user_id', 'created_at', 'updated_at', 'server_version', 'deleted_at')
       and row_data ? a.attname;

    if op = 'delete' then
      execute format('update %s t set deleted_at = now() where t.user_id = $1 and t.id = $2 returning to_jsonb(t)', rel)
        into written using uid, row_id;
    elsif current_row is null then
      execute format(
        'insert into %1$s as t (user_id, id%2$s) select $1, $2%3$s from jsonb_populate_record(null::%1$s, $3) r '
        'on conflict (user_id, id) do nothing returning to_jsonb(t)',
        rel, coalesce(', ' || cols, ''), coalesce(', ' || vals, ''))
        into written using uid, row_id, row_data - array['created_at', 'updated_at', 'server_version', 'deleted_at'];
    else
      execute format(
        'update %1$s t set %2$sdeleted_at = null from jsonb_populate_record(null::%1$s, $3) r '
        'where t.user_id = $1 and t.id = $2 returning to_jsonb(t)',
        rel, coalesce(sets || ', ', ''))
        into written using uid, row_id, row_data - array['created_at', 'updated_at', 'server_version', 'deleted_at'];
    end if;

    if written is null then
      -- Another request created the same id after our look-up: report it like any other conflict.
      execute format('select to_jsonb(t) from %s t where t.user_id = $1 and t.id = $2', rel)
        into current_row using uid, row_id;
      answer := jsonb_build_object('status', 'conflict', 'server_version', current_row -> 'server_version',
                                   'row', current_row);
    else
      answer := jsonb_build_object('status', 'applied', 'server_version', written -> 'server_version', 'row', written);
    end if;
  end if;

  insert into private.sync_requests (user_id, request_id, request, answer)
    values (uid, sync_write.request_id, this_request, answer);
  return answer;
end;
$$;

revoke all on function public.sync_write(uuid, text, text, bigint, jsonb) from public, anon;
grant execute on function public.sync_write(uuid, text, text, bigint, jsonb) to authenticated;

-- sync_write is now the only client write. Without insert or update privilege no other path
-- (REST table requests, GraphQL mutations) can skip the version check. Reads stay as they were.
do $$
declare
  t text;
begin
  foreach t in array array['plants', 'watering_schedules', 'care_events', 'growth_records', 'growth_photos'] loop
    execute format('revoke insert, update on table public.%I from authenticated', t);
    execute format('drop policy owner_insert on public.%I', t);
    execute format('drop policy owner_update on public.%I', t);
  end loop;
end;
$$;

-- Clients reach only rpc/ paths now; a table request of any method is refused before it runs.
create or replace function private.check_request() returns void
language plpgsql
set search_path = ''
as $$
begin
  if current_user in ('anon', 'authenticated')
     and coalesce(current_setting('request.method', true), '') <> 'OPTIONS'
     and coalesce(current_setting('request.path', true), '') not like '/rpc/%' then
    raise exception 'permission denied'
      using errcode = '42501',
            hint = 'Write with rpc/sync_write and read with rpc/read_own_rows.';
  end if;
end;
$$;
