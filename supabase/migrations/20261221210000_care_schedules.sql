-- Fertilizing and repotting schedules and their care history. See docs/care-schedules.md.
--
-- Three more synced tables, built like the others (20261220163135_owner_tables.sql): an id made on
-- the device, the owner user_id, created_at/updated_at/server_version/deleted_at set by
-- private.stamp_server_columns, a deleted_at tombstone instead of physical deletes, primary key
-- (user_id, id), and the plant reached through (user_id, plant_id).
--
-- * fertilizing_schedules, repotting_schedules: one live schedule per plant each, the same columns
--   as watering_schedules. interval_days runs from 1 to 365 days for fertilizing and from 1 to
--   1095 days (three years) for repotting. The device gives a schedule its plant's id, as it does
--   for watering schedules; the server does not require it.
-- * care_completions: a fertilizing or repotting the user marked done, with the device's local date
--   and zone (recorded_on, recorded_zone_id), the due date it closed and the next due date it set.
--   canceled_at marks a completion taken back. There is no request_id column as on care_events: a
--   resent write is caught by the request record of rpc/sync_write.
--
-- Access is the same as on every other table (20261221013000_sync_write.sql,
-- 20261221180000_withdrawal.sql): signed-in users may only read their own rows, with a live session;
-- they write only through rpc/sync_write; signed-out requests get nothing. They read them through
-- rpc/read_own_rows, which gets one key per new table.
--
-- rpc/sync_write treats the new tables as children of their plant, like watering schedules, care
-- events and growth records (20261221150000_delete_conflicts.sql): a write under a deleted plant is
-- a conflict carrying the plant; a plant delete must list their live rows in children with their
-- versions, and a refused plant delete lists them under their table names; an applied plant delete
-- tombstones them with the plant's deleted_at, and bringing the plant back brings back the ones
-- deleted with it. rpc/finish_withdrawal deletes them before the plants.
--
-- Every synced table also gets content_version, the server_version at which the row's own values
-- last changed, and rpc/sync_write judges a change of a live row against it (CF-1, CF-3; below).

create table public.fertilizing_schedules (
  id uuid not null,
  user_id uuid not null references auth.users (id) on delete cascade,
  plant_id uuid not null,
  interval_days integer not null check (interval_days between 1 and 365),
  next_due_on date not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  server_version bigint not null default 1,
  deleted_at timestamptz,
  primary key (user_id, id),
  foreign key (user_id, plant_id) references public.plants (user_id, id)
);

create unique index fertilizing_schedules_one_live_per_plant
  on public.fertilizing_schedules (user_id, plant_id) where deleted_at is null;

create table public.repotting_schedules (
  id uuid not null,
  user_id uuid not null references auth.users (id) on delete cascade,
  plant_id uuid not null,
  interval_days integer not null check (interval_days between 1 and 1095),
  next_due_on date not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  server_version bigint not null default 1,
  deleted_at timestamptz,
  primary key (user_id, id),
  foreign key (user_id, plant_id) references public.plants (user_id, id)
);

create unique index repotting_schedules_one_live_per_plant
  on public.repotting_schedules (user_id, plant_id) where deleted_at is null;

create table public.care_completions (
  id uuid not null,
  user_id uuid not null references auth.users (id) on delete cascade,
  plant_id uuid not null,
  care_type text not null check (care_type in ('fertilizing', 'repotting')),
  occurred_at timestamptz not null,
  recorded_on date not null,
  recorded_zone_id text not null,
  closed_due_on date not null,
  due_after_on date not null,
  canceled_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  server_version bigint not null default 1,
  deleted_at timestamptz,
  primary key (user_id, id),
  foreign key (user_id, plant_id) references public.plants (user_id, id)
);

create index care_completions_plant on public.care_completions (user_id, plant_id);

-- Server columns, owner-only reads with a live session, no client writes but rpc/sync_write.
do $$
declare
  t text;
begin
  foreach t in array array['fertilizing_schedules', 'repotting_schedules', 'care_completions'] loop
    execute format(
      'create trigger stamp_server_columns before insert or update on public.%I '
      'for each row execute function private.stamp_server_columns()', t);
    execute format('alter table public.%I enable row level security', t);
    execute format('revoke all on table public.%I from anon, authenticated', t);
    execute format('grant select on table public.%I to authenticated', t);
    execute format(
      'create policy owner_select on public.%I for select to authenticated '
      'using ((select auth.uid()) = user_id and (select private.session_ok()))', t);
    execute format(
      'create trigger check_writer_session before insert or update on public.%I '
      'for each row execute function private.check_writer_session()', t);
  end loop;
end;
$$;

-- content_version, on all eight synced tables: the server_version at which a row's own values last
-- changed. A plant's deletion and its return raise the server_version of everything under the plant
-- without changing a value, so server_version alone cannot tell a change a device made before them
-- from a change another device made meanwhile. private.stamp_server_columns keeps content_version:
-- it follows server_version when a domain column changes and stays when only server columns do
-- (deleted_at included). Rows from before this migration start at their server_version, filled
-- without the row triggers: it is no write of the row (no new version, no session).
do $$
declare
  t text;
begin
  foreach t in array array['plants', 'watering_schedules', 'care_events', 'growth_records', 'growth_photos',
                           'fertilizing_schedules', 'repotting_schedules', 'care_completions'] loop
    execute format('alter table public.%I add column content_version bigint', t);
    execute format('alter table public.%I disable trigger user', t);
    execute format('update public.%I set content_version = server_version', t);
    execute format('alter table public.%I enable trigger user', t);
    execute format(
      'alter table public.%I alter column content_version set not null, alter column content_version set default 1', t);
  end loop;
end;
$$;

-- As in 20261220163135_owner_tables.sql, and content_version with it.
create or replace function private.stamp_server_columns() returns trigger
language plpgsql
set search_path = ''
as $$
declare
  server_columns constant text[] := array['created_at', 'updated_at', 'server_version', 'content_version', 'deleted_at'];
begin
  if tg_op = 'UPDATE' then
    if new.id <> old.id or new.user_id <> old.user_id then
      raise exception 'id and user_id cannot change' using errcode = '42501';
    end if;
    new.created_at := old.created_at;
    new.server_version := old.server_version + 1;
    new.deleted_at := case when new.deleted_at is null then null else coalesce(old.deleted_at, now()) end;
    new.content_version := case when to_jsonb(new) - server_columns is distinct from to_jsonb(old) - server_columns
                                then new.server_version else old.content_version end;
  else
    new.created_at := now();
    new.server_version := 1;
    new.content_version := 1;
    new.deleted_at := case when new.deleted_at is null then null else now() end;
  end if;
  new.updated_at := now();
  return new;
end;
$$;

-- rpc/sync_write as in 20261221150000_delete_conflicts.sql (moved to private and wrapped by the
-- session check in 20261221180000_withdrawal.sql), with the three new tables added to the tables
-- it writes, to children, to the live records a plant delete is judged against, and to what a plant
-- delete tombstones and a revive brings back. public.sync_write is unchanged and calls this.
--
-- The version check of a live row changes (CF-1 against CF-3): a write applies when base_version
-- is anywhere from the row's content_version to its server_version, so on a version at which the
-- row already had the values it has now. A device that did not see the plant deleted and brought
-- back, by itself or by another device, still writes its change; a change another device made in
-- between raises content_version and is a conflict as before. A tombstone is written only on its
-- exact server_version (bringing a deleted record back is a pick made knowing the deletion). A
-- plant delete's children name each live record the same way: any version from its
-- content_version to its server_version.
--
-- Runs as its owner so clients need no write privilege on the tables. Every statement is
-- therefore scoped to the caller's user_id by hand; row level security does not apply here.
create or replace function private.sync_write(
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
     or table_name not in ('plants', 'watering_schedules', 'care_events', 'growth_records', 'growth_photos',
                           'fertilizing_schedules', 'repotting_schedules', 'care_completions') then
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
    -- {table: {id: version}}: only the six child tables, uuid ids, whole-number versions. CASE
    -- keeps each cast behind the check that makes it safe.
    if jsonb_typeof(children) <> 'object'
       or exists (
         select from jsonb_each(children) c
          where case
                  when c.key not in ('watering_schedules', 'care_events', 'growth_records',
                                     'fertilizing_schedules', 'repotting_schedules', 'care_completions') then true
                  when jsonb_typeof(c.value) <> 'object' then true
                  else exists (
                    select from jsonb_each(c.value) e
                     where case
                             when e.key !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' then true
                             when jsonb_typeof(e.value) <> 'number' then true
                             else (e.value #>> '{}')::numeric <> trunc((e.value #>> '{}')::numeric)
                           end)
                end) then
      raise exception 'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}'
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
                                 where c.user_id = uid and c.plant_id = row_id and c.deleted_at is null),
             'fertilizing_schedules', (select coalesce(jsonb_agg(to_jsonb(c) order by c.id), '[]')
                                         from public.fertilizing_schedules c
                                        where c.user_id = uid and c.plant_id = row_id and c.deleted_at is null),
             'repotting_schedules', (select coalesce(jsonb_agg(to_jsonb(c) order by c.id), '[]')
                                       from public.repotting_schedules c
                                      where c.user_id = uid and c.plant_id = row_id and c.deleted_at is null),
             'care_completions', (select coalesce(jsonb_agg(to_jsonb(c) order by c.id), '[]')
                                    from public.care_completions c
                                   where c.user_id = uid and c.plant_id = row_id and c.deleted_at is null))
      into live;
  end if;

  if parent_row ->> 'deleted_at' is not null then
    answer := jsonb_build_object('status', 'conflict', 'server_version', current_row -> 'server_version',
                                 'row', current_row, 'plant', parent_row);
  elsif (base_version is null and current_row is not null)
     or (base_version is not null
         and (current_row is null
              or base_version > (current_row ->> 'server_version')::bigint
              or base_version < (current_row ->> case when current_row ->> 'deleted_at' is null
                                                      then 'content_version' else 'server_version' end)::bigint)) then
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
                             where k.key::uuid = (r ->> 'id')::uuid
                               and (k.value #>> '{}')::numeric between (r ->> 'content_version')::numeric
                                                                   and (r ->> 'server_version')::numeric)) then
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
         and a.attname not in ('id', 'user_id', 'created_at', 'updated_at', 'server_version', 'content_version', 'deleted_at')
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
          update public.care_completions t set deleted_at = now()
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at is null;
          update public.fertilizing_schedules t set deleted_at = now()
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at is null;
          update public.repotting_schedules t set deleted_at = now()
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at is null;
        end if;
        execute format('update %s t set deleted_at = now() where t.user_id = $1 and t.id = $2 returning to_jsonb(t)', rel)
          into written using uid, row_id;
      elsif current_row is null then
        execute format(
          'insert into %1$s as t (user_id, id%2$s) select $1, $2%3$s from jsonb_populate_record(null::%1$s, $3) r '
          'on conflict (user_id, id) do nothing returning to_jsonb(t)',
          rel, coalesce(', ' || cols, ''), coalesce(', ' || vals, ''))
          into written using uid, row_id, row_data - array['created_at', 'updated_at', 'server_version', 'content_version', 'deleted_at'];
      else
        if table_name = 'plants' then
          old_deleted := (current_row ->> 'deleted_at')::timestamptz;
        end if;
        execute format(
          'update %1$s t set %2$sdeleted_at = null from jsonb_populate_record(null::%1$s, $3) r '
          'where t.user_id = $1 and t.id = $2 returning to_jsonb(t)',
          rel, coalesce(sets || ', ', ''))
          into written using uid, row_id, row_data - array['created_at', 'updated_at', 'server_version', 'content_version', 'deleted_at'];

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
          update public.fertilizing_schedules t set deleted_at = null
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at = old_deleted;
          update public.repotting_schedules t set deleted_at = null
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at = old_deleted;
          update public.care_completions t set deleted_at = null
           where t.user_id = uid and t.plant_id = row_id and t.deleted_at = old_deleted;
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

revoke all on function private.sync_write(uuid, text, text, bigint, jsonb, jsonb) from public, anon, authenticated;

-- The client read path: every row the caller owns, tombstones included, one array per table.
-- ponytail: whole snapshot; add a since-cursor when incremental pull needs one.
create or replace function public.read_own_rows() returns jsonb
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
                       where t.user_id = (select auth.uid())),
    'fertilizing_schedules', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.fertilizing_schedules t
                               where t.user_id = (select auth.uid())),
    'repotting_schedules', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.repotting_schedules t
                             where t.user_id = (select auth.uid())),
    'care_completions', (select coalesce(jsonb_agg(to_jsonb(t) order by t.id), '[]') from public.care_completions t
                          where t.user_id = (select auth.uid()))
  );
$$;

revoke all on function public.read_own_rows() from public, anon;
grant execute on function public.read_own_rows() to authenticated;

-- Deletes the records of an account being withdrawn, once no photo object of it is left in any
-- bucket (TW-4: photos first). Sessions that appeared since step 1 are noted as withdrawn too.
-- Children go before their plants.
create or replace function public.finish_withdrawal(target uuid) returns jsonb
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
  delete from public.care_completions where user_id = target;
  delete from public.fertilizing_schedules where user_id = target;
  delete from public.repotting_schedules where user_id = target;
  delete from public.plants where user_id = target;
  delete from private.sync_requests where user_id = target;
  return jsonb_build_object('user_id', target, 'status', 'records_deleted');
end;
$$;

revoke all on function public.finish_withdrawal(uuid) from public, anon, authenticated;
grant execute on function public.finish_withdrawal(uuid) to service_role;
