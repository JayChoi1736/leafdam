-- Leafdam server tables, first version. See docs/supabase-local.md.
--
-- Every table follows the data contract draft: an `id` made on the device, the owner `user_id`
-- (auth.users), `created_at`/`updated_at`/`server_version` set by the server, and a `deleted_at`
-- tombstone instead of physical deletes. Domain columns mirror the device's Room tables
-- (shared/src/commonMain/kotlin/app/leafdam/data/LeafdamDatabase.kt): epoch days become `date`,
-- epoch milliseconds `timestamptz`, and device-clock times keep a `client_` prefix.
--
-- The primary key is (user_id, id) and children point at their parent through
-- (user_id, parent_id). A row can therefore only reference rows of the same owner, and reusing an
-- id that another account already has neither fails nor tells the caller that the id exists.

create schema private;

-- Server-owned columns. Whatever the client sends for them is replaced, so device clocks never
-- decide created_at, updated_at, deleted_at or the version. Every update raises server_version
-- by one. id and user_id are fixed once the row exists.
create function private.stamp_server_columns() returns trigger
language plpgsql
set search_path = ''
as $$
begin
  if tg_op = 'UPDATE' then
    if new.id <> old.id or new.user_id <> old.user_id then
      raise exception 'id and user_id cannot change' using errcode = '42501';
    end if;
    new.created_at := old.created_at;
    new.server_version := old.server_version + 1;
    new.deleted_at := case when new.deleted_at is null then null else coalesce(old.deleted_at, now()) end;
  else
    new.created_at := now();
    new.server_version := 1;
    new.deleted_at := case when new.deleted_at is null then null else now() end;
  end if;
  new.updated_at := now();
  return new;
end;
$$;

revoke all on function private.stamp_server_columns() from public;

create table public.plants (
  id uuid not null,
  user_id uuid not null references auth.users (id) on delete cascade,
  name text not null check (btrim(name) <> ''),
  location text,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  server_version bigint not null default 1,
  deleted_at timestamptz,
  primary key (user_id, id)
);

-- One live schedule per plant; the interval range is the app's form rule (MAX_SCHEDULE_DAYS).
create table public.watering_schedules (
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

create unique index watering_schedules_one_live_per_plant
  on public.watering_schedules (user_id, plant_id) where deleted_at is null;

-- Watering completions, snoozes and skips. request_id is the idempotency key of the write that
-- created the event: unique per owner, so a resent request cannot add a second event.
-- recorded_on/recorded_zone_id are the device's local date and zone (WD-2), null together only
-- for events recorded before the device stored them.
create table public.care_events (
  id uuid not null,
  user_id uuid not null references auth.users (id) on delete cascade,
  plant_id uuid not null,
  request_id uuid not null,
  kind text not null check (kind in ('completed', 'snoozed', 'skipped')),
  occurred_at timestamptz not null,
  recorded_on date,
  recorded_zone_id text,
  closed_due_on date,
  due_after_on date,
  canceled_at timestamptz,
  corrected_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  server_version bigint not null default 1,
  deleted_at timestamptz,
  primary key (user_id, id),
  unique (user_id, request_id),
  foreign key (user_id, plant_id) references public.plants (user_id, id),
  check ((recorded_on is null) = (recorded_zone_id is null))
);

create index care_events_plant on public.care_events (user_id, plant_id);

-- Growth notes. Photo metadata hangs off these, as on the device.
create table public.growth_records (
  id uuid not null,
  user_id uuid not null references auth.users (id) on delete cascade,
  plant_id uuid not null,
  record_date date not null,
  memo text not null default '',
  client_created_at timestamptz not null,
  client_updated_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  server_version bigint not null default 1,
  deleted_at timestamptz,
  primary key (user_id, id),
  foreign key (user_id, plant_id) references public.plants (user_id, id)
);

create index growth_records_plant on public.growth_records (user_id, plant_id);

-- Photo metadata only: owner, upload state and the object reference. The bytes live in the
-- private growth-photos bucket under <user_id>/. The device's picker URI never leaves the device.
create table public.growth_photos (
  id uuid not null,
  user_id uuid not null references auth.users (id) on delete cascade,
  record_id uuid not null,
  mime_type text,
  byte_size bigint not null check (byte_size >= 0),
  upload_state text not null default 'pending' check (upload_state in ('pending', 'uploaded')),
  object_path text,
  client_added_at timestamptz not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  server_version bigint not null default 1,
  deleted_at timestamptz,
  primary key (user_id, id),
  foreign key (user_id, record_id) references public.growth_records (user_id, id),
  check (starts_with(object_path, user_id::text || '/')),
  check (upload_state = 'pending' or object_path is not null)
);

create unique index growth_photos_one_live_per_record
  on public.growth_photos (user_id, record_id) where deleted_at is null;

-- Owner-only access, the same on every table. Signed-in users may read, create and change only
-- their own rows. Nobody but the server deletes rows: clients delete by setting deleted_at, and
-- rows go away physically only when the auth user is deleted (on delete cascade). Signed-out
-- requests (anon) get no privileges at all.
do $$
declare
  t text;
begin
  foreach t in array array['plants', 'watering_schedules', 'care_events', 'growth_records', 'growth_photos'] loop
    execute format(
      'create trigger stamp_server_columns before insert or update on public.%I '
      'for each row execute function private.stamp_server_columns()', t);
    execute format('alter table public.%I enable row level security', t);
    execute format('revoke all on table public.%I from anon, authenticated', t);
    execute format('grant select, insert, update on table public.%I to authenticated', t);
    execute format(
      'create policy owner_select on public.%I for select to authenticated '
      'using ((select auth.uid()) = user_id)', t);
    execute format(
      'create policy owner_insert on public.%I for insert to authenticated '
      'with check ((select auth.uid()) = user_id)', t);
    execute format(
      'create policy owner_update on public.%I for update to authenticated '
      'using ((select auth.uid()) = user_id) with check ((select auth.uid()) = user_id)', t);
  end loop;
end;
$$;

-- Private photo bucket. An object's first path segment is its owner's user_id, and only that
-- user may read, upload, overwrite or delete it. No policy exists for anon.
insert into storage.buckets (id, name, public) values ('growth-photos', 'growth-photos', false);

create policy growth_photos_owner_select on storage.objects for select to authenticated
  using (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text);

create policy growth_photos_owner_insert on storage.objects for insert to authenticated
  with check (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text);

create policy growth_photos_owner_update on storage.objects for update to authenticated
  using (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text)
  with check (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text);

create policy growth_photos_owner_delete on storage.objects for delete to authenticated
  using (bucket_id = 'growth-photos' and (storage.foldername(name))[1] = (select auth.uid())::text);
