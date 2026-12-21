-- Private photo storage for growth records. See docs/photo-storage.md.
--
-- The growth-photos bucket and its owner-only object policies exist since the first migration:
-- an object's first path segment is its owner's user_id, only that user reads, uploads,
-- overwrites or deletes it, and there is no public URL. This migration adds what the app's upload
-- queue relies on:
--
-- * Bucket limits the app also applies before uploading: 20 MiB (MAX_GROWTH_PHOTO_BYTES) and image
--   types only. Storage refuses anything else, so a refusal is final and the app stops retrying.
-- * One object per photo: a photo's object is <user_id>/<photo id>. A photo id never names two
--   objects and a resent upload lands on the same key, where Storage refuses a second copy.
-- * Photo metadata says 'uploaded' only while that object exists. Another device trusts the
--   metadata and fetches the object through a signed URL; it never sees a photo that is not there.
--
-- Photos recorded before this migration keep their object where it is. The earlier rule only put
-- the object in its owner's folder, and a client could name it freely (<user_id>/<photo id>.jpg).
-- Storage cannot rename an object from SQL, so such a photo keeps its object_path, and the app
-- reads the path from the metadata. Existing rows are not checked here; the rules below apply to
-- every write from now on.

update storage.buckets
   set file_size_limit = 20 * 1024 * 1024,
       allowed_mime_types = array['image/*']
 where id = 'growth-photos';

-- Runs inside rpc/sync_write, the only client write. A path set from now on is
-- <user_id>/<photo id>; a path already on the row (one recorded before this migration) may stay.
-- A tombstone needs no object: the app deletes the object first, then marks the metadata deleted.
create function private.check_photo_object() returns trigger
language plpgsql
security definer
set search_path = ''
as $$
begin
  if new.object_path is not null
     and new.object_path <> new.user_id::text || '/' || new.id::text
     and (tg_op = 'INSERT' or new.object_path is distinct from old.object_path) then
    raise exception 'photo object path must be <user_id>/<photo id>' using errcode = '23514';
  end if;
  if new.deleted_at is null and new.upload_state = 'uploaded'
     and not exists (select from storage.objects o
                      where o.bucket_id = 'growth-photos' and o.name = new.object_path) then
    raise exception 'photo object is missing' using errcode = '23514';
  end if;
  return new;
end;
$$;

revoke all on function private.check_photo_object() from public;

create trigger check_photo_object before insert or update on public.growth_photos
  for each row execute function private.check_photo_object();
