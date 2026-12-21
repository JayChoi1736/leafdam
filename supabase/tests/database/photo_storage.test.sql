-- Photo storage rules of docs/photo-storage.md: the private bucket's limits, one object per photo
-- (<user_id>/<photo id>), and photo metadata that says 'uploaded' only while that object exists.
-- A, B and C are signed-in accounts; "signed out" is a request without a session (anon). C has a
-- photo from before these rules. Everything runs in one transaction and is rolled back.
begin;
create extension if not exists pgtap with schema extensions;
select plan(29);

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

create function tests.affected(statement text) returns integer language plpgsql as $$
declare
  n integer;
begin
  execute statement;
  get diagnostics n = row_count;
  return n;
end;
$$;

-- One client write through rpc/sync_write with request id cccccccc-...-<n>; returns the status.
create function tests.write(request int, table_name text, op text, base_version bigint, row_data jsonb)
returns text language sql as $$
  select public.sync_write(('cccccccc-0000-4000-8000-' || lpad(request::text, 12, '0'))::uuid,
                           table_name, op, base_version, row_data) ->> 'status'
$$;

-- Photo metadata as the app sends it once the object is up.
create function tests.uploaded_photo(id uuid, owner uuid, record uuid, path text) returns jsonb language sql as $$
  select jsonb_build_object('id', id, 'user_id', owner, 'record_id', record, 'mime_type', 'image/jpeg',
                            'byte_size', 4, 'client_added_at', '2026-12-21 09:00+09',
                            'upload_state', 'uploaded', 'object_path', path)
$$;

grant execute on all functions in schema tests to anon, authenticated, service_role;

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-00000000000a', 'a@leafdam.test', 'authenticated', 'authenticated'),
  ('00000000-0000-4000-8000-00000000000b', 'b@leafdam.test', 'authenticated', 'authenticated');

select set_config('storage.allow_delete_query', 'true', true);

-- ---------------------------------------------------------------------------------------------
-- Structure.
-- ---------------------------------------------------------------------------------------------

select results_eq(
  $$ select public, file_size_limit, allowed_mime_types from storage.buckets where id = 'growth-photos' $$,
  $$ values (false, 20971520::bigint, array['image/*']) $$,
  'growth-photos is private, takes at most 20 MiB per object and only image types');

select has_trigger('public', 'growth_photos', 'check_photo_object',
  'photo metadata writes check the object path and that the object exists');

select is(
  has_function_privilege('anon', 'private.check_photo_object()', 'execute')
    or has_function_privilege('authenticated', 'private.check_photo_object()', 'execute'),
  false, 'clients cannot call the object check themselves');

-- ---------------------------------------------------------------------------------------------
-- C's photo from before the photo storage migration: its object is <user_id>/<photo id>.jpg, a
-- name the earlier rule allowed. Written with the photo check off, as it was before the check
-- existed (scripts/supabase_photo_upgrade_e2e.py runs the real upgrade).
-- ---------------------------------------------------------------------------------------------

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-00000000000c', 'c@leafdam.test', 'authenticated', 'authenticated');
insert into public.plants (id, user_id, name) values
  ('61000000-0000-4000-8000-0000000000c0', '00000000-0000-4000-8000-00000000000c', '고무나무');
insert into public.growth_records (id, user_id, plant_id, record_date, memo, client_created_at) values
  ('62000000-0000-4000-8000-0000000000c0', '00000000-0000-4000-8000-00000000000c',
   '61000000-0000-4000-8000-0000000000c0', '2026-12-20', '예전 메모', '2026-12-20 09:00+09');
insert into storage.objects (bucket_id, name, owner_id) values
  ('growth-photos', '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c1.jpg',
   '00000000-0000-4000-8000-00000000000c'),
  ('growth-photos', '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c1.png',
   '00000000-0000-4000-8000-00000000000c'),
  ('growth-photos', '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c2.jpg',
   '00000000-0000-4000-8000-00000000000c');
alter table public.growth_photos disable trigger check_photo_object;
insert into public.growth_photos (id, user_id, record_id, mime_type, byte_size, upload_state, object_path,
                                  client_added_at) values
  ('63000000-0000-4000-8000-0000000000c1', '00000000-0000-4000-8000-00000000000c',
   '62000000-0000-4000-8000-0000000000c0', 'image/jpeg', 4, 'uploaded',
   '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c1.jpg', '2026-12-20 09:00+09');
alter table public.growth_photos enable trigger check_photo_object;

select tests.act_as('00000000-0000-4000-8000-00000000000c');

select results_eq(
  $$ select e->>'id', e->>'upload_state', e->>'object_path', e->>'server_version'
       from jsonb_array_elements(public.read_own_rows() -> 'growth_photos') e $$,
  $$ values ('63000000-0000-4000-8000-0000000000c1', 'uploaded',
             '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c1.jpg', '1') $$,
  'an old photo keeps its .jpg path in the metadata C reads');

select results_eq(
  $$ select count(*)::int from storage.objects
      where bucket_id = 'growth-photos'
        and name = '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c1.jpg' $$,
  $$ values (1) $$,
  'C reads the old photo''s object at that path, so Storage signs it for C');

select tests.act_as('00000000-0000-4000-8000-00000000000b');

select is_empty(
  $$ select 1 from storage.objects where bucket_id = 'growth-photos'
       and name like '00000000-0000-4000-8000-00000000000c/%' $$,
  'AC-04 B cannot read C''s old object either');

select tests.act_as('00000000-0000-4000-8000-00000000000c');

select is(
  tests.write(20, 'growth_photos', 'upsert', 1,
              tests.uploaded_photo('63000000-0000-4000-8000-0000000000c1', '00000000-0000-4000-8000-00000000000c',
                                   '62000000-0000-4000-8000-0000000000c0',
                                   '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c1.jpg')),
  'applied', 'the old photo''s metadata is still written with its own path');

select throws_ok(
  $$ select tests.write(21, 'growth_photos', 'upsert', 2,
                        tests.uploaded_photo('63000000-0000-4000-8000-0000000000c1', '00000000-0000-4000-8000-00000000000c',
                                             '62000000-0000-4000-8000-0000000000c0',
                                             '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c1.png')) $$,
  '23514', 'photo object path must be <user_id>/<photo id>',
  'P-2 the old photo cannot be pointed at another name, even an existing object');

select is(
  tests.write(22, 'growth_photos', 'delete', 2,
              '{"id": "63000000-0000-4000-8000-0000000000c1", "user_id": "00000000-0000-4000-8000-00000000000c"}'),
  'applied', 'C tombstones the old photo');

select throws_ok(
  $$ select tests.write(23, 'growth_photos', 'upsert', null,
                        tests.uploaded_photo('63000000-0000-4000-8000-0000000000c2', '00000000-0000-4000-8000-00000000000c',
                                             '62000000-0000-4000-8000-0000000000c0',
                                             '00000000-0000-4000-8000-00000000000c/63000000-0000-4000-8000-0000000000c2.jpg')) $$,
  '23514', 'photo object path must be <user_id>/<photo id>',
  'P-2 a new photo cannot use a .jpg name, even with its object there');

-- ---------------------------------------------------------------------------------------------
-- A's photo: the object first, then the metadata.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000a');

select is(
  tests.write(1, 'plants', 'upsert', null,
              '{"id": "61000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "name": "몬스테라"}')
  || '/' ||
  tests.write(2, 'growth_records', 'upsert', null,
              '{"id": "62000000-0000-4000-8000-00000000000a", "user_id": "00000000-0000-4000-8000-00000000000a",
                "plant_id": "61000000-0000-4000-8000-00000000000a", "record_date": "2026-12-21", "memo": "새 잎",
                "client_created_at": "2026-12-21 09:00+09"}'),
  'applied/applied', 'A creates a plant and a growth record');

select throws_ok(
  $$ select tests.write(3, 'growth_photos', 'upsert', null,
                        tests.uploaded_photo('63000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000a',
                                             '62000000-0000-4000-8000-00000000000a',
                                             '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1')) $$,
  '23514', 'photo object is missing',
  'PH-02 metadata cannot say uploaded before the object is there');

select is_empty($$ select 1 from public.growth_photos $$, 'the refused write left no metadata');

select lives_ok(
  $$ insert into storage.objects (bucket_id, name, owner_id) values
       ('growth-photos', '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1',
        '00000000-0000-4000-8000-00000000000a'),
       ('growth-photos', '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a2',
        '00000000-0000-4000-8000-00000000000a') $$,
  'A uploads two objects into their own folder, each named by its photo id');

select throws_ok(
  $$ select tests.write(4, 'growth_photos', 'upsert', null,
                        tests.uploaded_photo('63000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000a',
                                             '62000000-0000-4000-8000-00000000000a',
                                             '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a2')) $$,
  '23514', null,
  'P-2 a photo cannot point at the object of another photo id, even an existing one');

select is(
  tests.write(5, 'growth_photos', 'upsert', null,
              tests.uploaded_photo('63000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000a',
                                   '62000000-0000-4000-8000-00000000000a',
                                   '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1')),
  'applied', 'A records the uploaded photo once its object exists');

select is(
  tests.write(5, 'growth_photos', 'upsert', null,
              tests.uploaded_photo('63000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000a',
                                   '62000000-0000-4000-8000-00000000000a',
                                   '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1')),
  'applied', 'PH-03b the same request resent gets the recorded answer');

select results_eq(
  $$ select e->>'id', e->>'upload_state', e->>'object_path', e->>'server_version'
       from jsonb_array_elements(public.read_own_rows() -> 'growth_photos') e $$,
  $$ values ('63000000-0000-4000-8000-0000000000a1', 'uploaded',
             '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1', '1') $$,
  'P-2 one metadata row for the photo, version 1, after the resend');

-- ---------------------------------------------------------------------------------------------
-- B and signed-out requests on A's photo.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000b');

select is_empty(
  $$ select 1 from storage.objects where bucket_id = 'growth-photos'
       and name like '00000000-0000-4000-8000-00000000000a/%' $$,
  'AC-04 B cannot read A''s objects, so Storage cannot sign or serve them for B');

select is(
  tests.write(6, 'plants', 'upsert', null,
              '{"id": "61000000-0000-4000-8000-00000000000b", "user_id": "00000000-0000-4000-8000-00000000000b",
                "name": "스투키"}')
  || '/' ||
  tests.write(7, 'growth_records', 'upsert', null,
              '{"id": "62000000-0000-4000-8000-00000000000b", "user_id": "00000000-0000-4000-8000-00000000000b",
                "plant_id": "61000000-0000-4000-8000-00000000000b", "record_date": "2026-12-21", "memo": "B",
                "client_created_at": "2026-12-21 09:00+09"}'),
  'applied/applied', 'B creates their own plant and growth record');

select throws_ok(
  $$ select tests.write(8, 'growth_photos', 'upsert', null,
                        tests.uploaded_photo('63000000-0000-4000-8000-0000000000b1', '00000000-0000-4000-8000-00000000000b',
                                             '62000000-0000-4000-8000-00000000000b',
                                             '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1')) $$,
  '23514', null,
  'AC-04 B cannot record A''s object as a photo of their own');

select throws_ok(
  $$ select tests.write(9, 'growth_photos', 'upsert', null,
                        tests.uploaded_photo('63000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000b',
                                             '62000000-0000-4000-8000-00000000000b',
                                             '00000000-0000-4000-8000-00000000000b/63000000-0000-4000-8000-0000000000a1')) $$,
  '23514', 'photo object is missing',
  'AC-04 B cannot record a photo under A''s photo id without an object of their own');

select tests.act_as(null);

select is_empty($$ select 1 from storage.objects where bucket_id = 'growth-photos' $$,
  'AC-07 signed-out requests see no photo object');

-- ---------------------------------------------------------------------------------------------
-- A replaces the photo: delete the old object, tombstone its metadata, then the new photo.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-00000000000a');
select set_config('storage.operation', 'storage.object.delete', true);

select is(
  tests.affected($$ delete from storage.objects
                    where bucket_id = 'growth-photos'
                      and name = '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1' $$),
  1, 'A deletes the old photo''s object');

select set_config('storage.operation', '', true);

select is(
  tests.write(10, 'growth_photos', 'delete', 1,
              '{"id": "63000000-0000-4000-8000-0000000000a1", "user_id": "00000000-0000-4000-8000-00000000000a"}'),
  'applied', 'A tombstones the old photo''s metadata; a tombstone needs no object');

select is(
  tests.write(11, 'growth_photos', 'upsert', null,
              tests.uploaded_photo('63000000-0000-4000-8000-0000000000a2', '00000000-0000-4000-8000-00000000000a',
                                   '62000000-0000-4000-8000-00000000000a',
                                   '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a2')),
  'applied', 'A records the new photo of the same record');

select throws_ok(
  $$ select tests.write(12, 'growth_photos', 'upsert', 2,
                        tests.uploaded_photo('63000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-00000000000a',
                                             '62000000-0000-4000-8000-00000000000a',
                                             '00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a1')) $$,
  '23514', 'photo object is missing',
  'the old photo cannot come back as uploaded once its object is gone');

select results_eq(
  $$ select e->>'id', e->>'deleted_at' is not null, e->>'server_version'
       from jsonb_array_elements(public.read_own_rows() -> 'growth_photos') e order by e->>'id' $$,
  $$ values ('63000000-0000-4000-8000-0000000000a1', true, '2'),
            ('63000000-0000-4000-8000-0000000000a2', false, '1') $$,
  'the record has one live photo, the new one; the old one is a tombstone');

select results_eq(
  $$ select name from storage.objects where bucket_id = 'growth-photos' order by name $$,
  $$ values ('00000000-0000-4000-8000-00000000000a/63000000-0000-4000-8000-0000000000a2'::text) $$,
  'one object per live photo is left');

select * from finish();
rollback;
