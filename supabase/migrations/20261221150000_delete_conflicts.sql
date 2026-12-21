-- Delete against edit, for single rows and for whole plants. See docs/supabase-local.md
-- ("버전 비교 쓰기") and docs/sync-conflicts.md (CF-2, CF-3; SYNC-07, SYNC-08, SYNC-09).
--
-- rpc/sync_write keeps everything of 20261221013000_sync_write.sql (owner check first, request
-- records, one answer per request_id, the version check, answers {status, server_version, row})
-- and adds one parameter and three rules. Nothing is merged automatically: the server only
-- refuses what would silently throw away something the writing device has not seen, and hands
-- the device the rows it needs to decide (CF-2, CF-3).
--
--   children  only for op delete on plants: the live records the device knew of when it deleted
--             the plant, as {"watering_schedules": {id: server_version}, "care_events": {...},
--             "growth_records": {...}}. Any key may be left out; null means the device knew of
--             none. Any other table or op with children, or any other shape, is refused (22023).
--
-- 1. A child write (upsert or delete in watering_schedules, care_events, growth_records or
--    growth_photos) under a plant that is a tombstone is a conflict, whatever its base_version:
--      {"status": "conflict", "server_version": n, "row": {...}, "plant": {...}}
--    server_version and row are the child's current ones, null if the server has none; plant is
--    the plant's tombstone. Nothing is written, so a record made on another device never ends up
--    live under a deleted plant. The device decides whether to bring the plant back.
-- 2. Deleting a plant whose version matches succeeds only if every LIVE watering schedule, care
--    event and growth record of the plant is in children with exactly its server_version.
--    Entries for rows that are tombstones or that the server lacks are ignored. Otherwise nothing
--    is written and the answer lists what the server has live, so the device sees what the other
--    device added or changed meanwhile:
--      {"status": "conflict", "server_version": n, "row": {plant}, "children":
--        {"watering_schedules": [...], "care_events": [...], "growth_records": [...]}}
--    When it succeeds, the same transaction tombstones the plant's live schedules, events,
--    records and the photos of those records, and the plant: one deleted_at, one version raise
--    for each. Photos are not in children; they follow their record. A deletion of a live plant
--    refused for its base_version lists the live records the same way.
-- 3. Bringing a tombstoned plant back (upsert on its tombstone's version) also brings back the
--    schedules, events and records whose deleted_at equals the plant's old one: they were deleted
--    together with it. Rows deleted on their own earlier keep their own, different, deleted_at
--    and stay tombstones. Photos deleted with the plant come back too, except uploaded ones whose
--    object is gone from storage: live metadata must not point at a missing object.
--
-- Locks are taken in one order, plant first and then the row: a child write locks its plant
-- for share before it looks at the child row, a plant delete or revive has the plant locked for
-- update before it touches the children. A child write racing a plant delete therefore waits
-- for it and then sees the tombstone, and the two cannot deadlock.
--
-- Tombstones are never removed; they stay until the account is deleted. read_own_rows is
-- unchanged and lists them.

-- ponytail: the rows a delete tombstones are scanned by (user_id, plant_id) / record; add an index
-- on growth_photos (user_id, record_id) when plants have thousands of photos.

drop function public.sync_write(uuid, text, text, bigint, jsonb);

-- Runs as its owner so clients need no write privilege on the tables. Every statement is
-- therefore scoped to the caller's user_id by hand; row level security does not apply here.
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
declare
  uid uuid := auth.uid();
  rel regclass;
  row_id uuid;
  this_request jsonb;
  prior record;
  parent_id uuid;
  parent_row jsonb;
  current_row jsonb;
  written jsonb;
  answer jsonb;
  live jsonb;
  old_deleted timestamptz;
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
  if children is not null then
    if table_name <> 'plants' or op <> 'delete' then
      raise exception 'children is only for deleting a plant' using errcode = '22023';
    end if;
    -- {table: {id: version}}: only the three child tables, uuid ids, whole-number versions. CASE
    -- keeps each cast behind the check that makes it safe.
    if jsonb_typeof(children) <> 'object'
       or exists (
         select from jsonb_each(children) c
          where case
                  when c.key not in ('watering_schedules', 'care_events', 'growth_records') then true
                  when jsonb_typeof(c.value) <> 'object' then true
                  else exists (
                    select from jsonb_each(c.value) e
                     where case
                             when e.key !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' then true
                             when jsonb_typeof(e.value) <> 'number' then true
                             else (e.value #>> '{}')::numeric <> trunc((e.value #>> '{}')::numeric)
                           end)
                end) then
      raise exception 'children must map watering_schedules, care_events and growth_records to {id: server_version}'
        using errcode = '22023';
    end if;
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

  -- children is part of the request only when sent, so a request recorded before it existed
  -- still equals itself when resent.
  this_request := jsonb_build_object('table_name', table_name, 'op', op,
                                     'base_version', base_version, 'row_data', row_data);
  if children is not null then
    this_request := this_request || jsonb_build_object('children', children);
  end if;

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

  -- A child's plant: the one the write names, else the one the stored row has. A photo belongs to
  -- a record and reaches its plant through it. The plant is locked before the child row is.
  if table_name = 'growth_photos' then
    select g.plant_id into parent_id
      from public.growth_records g
     where g.user_id = uid
       and g.id = coalesce((row_data ->> 'record_id')::uuid,
                           (select p.record_id from public.growth_photos p where p.user_id = uid and p.id = row_id));
  elsif table_name <> 'plants' then
    execute format('select t.plant_id from %s t where t.user_id = $1 and t.id = $2', rel)
      into parent_id using uid, row_id;
    parent_id := coalesce((row_data ->> 'plant_id')::uuid, parent_id);
  end if;
  if parent_id is not null then
    select to_jsonb(p) into parent_row
      from public.plants p
     where p.user_id = uid and p.id = parent_id
       for share;
  end if;

  execute format('select to_jsonb(t) from %s t where t.user_id = $1 and t.id = $2 for update', rel)
    into current_row using uid, row_id;

  -- A plant deletion is judged against the plant's live records too. Every answer that refuses the
  -- deletion of a live plant lists them, so the device can show what the server has and delete
  -- again knowing all of it. The plant row is locked, so nothing can be added under it meanwhile.
  if table_name = 'plants' and op = 'delete' and current_row is not null and current_row ->> 'deleted_at' is null then
    select jsonb_build_object(
             'watering_schedules', (select coalesce(jsonb_agg(to_jsonb(c) order by c.id), '[]')
                                      from public.watering_schedules c
                                     where c.user_id = uid and c.plant_id = row_id and c.deleted_at is null),
             'care_events', (select coalesce(jsonb_agg(to_jsonb(c) order by c.id), '[]')
                               from public.care_events c
                              where c.user_id = uid and c.plant_id = row_id and c.deleted_at is null),
             'growth_records', (select coalesce(jsonb_agg(to_jsonb(c) order by c.id), '[]')
                                  from public.growth_records c
                                 where c.user_id = uid and c.plant_id = row_id and c.deleted_at is null))
      into live;
  end if;

  if parent_row ->> 'deleted_at' is not null then
    answer := jsonb_build_object('status', 'conflict', 'server_version', current_row -> 'server_version',
                                 'row', current_row, 'plant', parent_row);
  elsif (base_version is null and current_row is not null)
     or (base_version is not null
         and (current_row is null or (current_row ->> 'server_version')::bigint <> base_version)) then
    answer := jsonb_build_object('status', 'conflict', 'server_version', current_row -> 'server_version',
                                 'row', current_row);
    if live is not null then
      answer := answer || jsonb_build_object('children', live);
    end if;
  else
    if live is not null
       and exists (
         select from jsonb_each(live) l, jsonb_array_elements(l.value) r
          where not exists (select from jsonb_each(coalesce(children -> l.key, '{}')) k
                             where k.key::uuid = (r ->> 'id')::uuid and k.value = r -> 'server_version')) then
      answer := jsonb_build_object('status', 'conflict', 'server_version', current_row -> 'server_version',
                                   'row', current_row, 'children', live);
    end if;

    if answer is null then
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
        if table_name = 'plants' then
          update public.growth_photos t set deleted_at = now()
           where t.user_id = uid and t.deleted_at is null
             and t.record_id in (select g.id from public.growth_records g where g.user_id = uid and g.plant_id = row_id);
          update public.growth_records t set deleted_at = now()
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at is null;
          update public.care_events t set deleted_at = now()
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at is null;
          update public.watering_schedules t set deleted_at = now()
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at is null;
        end if;
        execute format('update %s t set deleted_at = now() where t.user_id = $1 and t.id = $2 returning to_jsonb(t)', rel)
          into written using uid, row_id;
      elsif current_row is null then
        execute format(
          'insert into %1$s as t (user_id, id%2$s) select $1, $2%3$s from jsonb_populate_record(null::%1$s, $3) r '
          'on conflict (user_id, id) do nothing returning to_jsonb(t)',
          rel, coalesce(', ' || cols, ''), coalesce(', ' || vals, ''))
          into written using uid, row_id, row_data - array['created_at', 'updated_at', 'server_version', 'deleted_at'];
      else
        if table_name = 'plants' then
          old_deleted := (current_row ->> 'deleted_at')::timestamptz;
        end if;
        execute format(
          'update %1$s t set %2$sdeleted_at = null from jsonb_populate_record(null::%1$s, $3) r '
          'where t.user_id = $1 and t.id = $2 returning to_jsonb(t)',
          rel, coalesce(sets || ', ', ''))
          into written using uid, row_id, row_data - array['created_at', 'updated_at', 'server_version', 'deleted_at'];

        if old_deleted is not null then
          -- The plant was a tombstone: bring back what was deleted together with it.
          update public.watering_schedules t set deleted_at = null
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at = old_deleted;
          update public.care_events t set deleted_at = null
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at = old_deleted;
          update public.growth_records t set deleted_at = null
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at = old_deleted;
          update public.growth_photos t set deleted_at = null
           where t.user_id = uid and t.deleted_at = old_deleted
             and t.record_id in (select g.id from public.growth_records g where g.user_id = uid and g.plant_id = row_id)
             and (t.upload_state <> 'uploaded'
                  or exists (select from storage.objects o
                              where o.bucket_id = 'growth-photos' and o.name = t.object_path));
        end if;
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
  end if;

  insert into private.sync_requests (user_id, request_id, request, answer)
    values (uid, sync_write.request_id, this_request, answer);
  return answer;
end;
$$;

revoke all on function public.sync_write(uuid, text, text, bigint, jsonb, jsonb) from public, anon;
grant execute on function public.sync_write(uuid, text, text, bigint, jsonb, jsonb) to authenticated;
