-- Fertilizing and repotting schedules and care completions (docs/care-schedules.md,
-- supabase/migrations/*_care_schedules.sql).
--
-- A and B are two signed-in accounts. The three new tables are built and guarded like the others
-- (read own rows with a live session, write only through rpc/sync_write); writes are
-- version-checked and idempotent; one live schedule per plant; the interval and care_type checks;
-- the new rows are children of their plant in a plant delete (listed in a refused delete,
-- tombstoned with an applied one, brought back with the plant); an ended session is refused; and
-- finishing a withdrawal removes them. Everything is rolled back, so every statement shares one
-- now(): an "earlier" tombstone is made by moving its deleted_at back with the stamping trigger
-- switched off.
begin;
create extension if not exists pgtap with schema extensions;
select plan(73);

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
  perform tests.ensure_session(uid);
  perform set_config('role', 'authenticated', true);
  perform set_config('request.jwt.claims', json_build_object('sub', uid, 'role', 'authenticated', 'session_id', uid)::text, true);
end;
$$;

-- A token of uid naming session sid, whether or not that session exists.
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

-- Request ids ca000000-...-<n>.
create function tests.req(n int) returns uuid language sql as $$
  select ('ca000000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid
$$;

-- Row ids f<kind>000000-...-<n in hex>: f1 plants, f2 fertilizing schedules and f3 repotting
-- schedules with an id other than their plant's, f4 care completions.
create function tests.id(kind text, n int) returns uuid language sql as $$
  select (case kind when 'plant' then 'f1' when 'fert' then 'f2' when 'repot' then 'f3' else 'f4' end
          || '000000-0000-4000-8000-' || lpad(to_hex(n), 12, '0'))::uuid
$$;

-- A row as the device sends it: its id, the signed-in owner, and the given columns.
create function tests.row(id uuid, cols jsonb default '{}') returns jsonb language sql as $$
  select jsonb_build_object('id', id, 'user_id', auth.uid()) || cols
$$;

create function tests.plant(n int, name text default '몬스테라') returns jsonb language sql as $$
  select tests.row(tests.id('plant', n), jsonb_build_object('name', name))
$$;

-- Schedules take their plant's id, as the app gives them, unless another id is named.
create function tests.water(plant int) returns jsonb language sql as $$
  select tests.row(tests.id('plant', plant), jsonb_build_object(
    'plant_id', tests.id('plant', plant), 'interval_days', 7, 'next_due_on', '2026-12-28'))
$$;

create function tests.fert(plant int, days int default 14, id uuid default null) returns jsonb language sql as $$
  select tests.row(coalesce(id, tests.id('plant', plant)), jsonb_build_object(
    'plant_id', tests.id('plant', plant), 'interval_days', days, 'next_due_on', '2027-01-04'))
$$;

create function tests.repot(plant int, days int default 365, id uuid default null) returns jsonb language sql as $$
  select tests.row(coalesce(id, tests.id('plant', plant)), jsonb_build_object(
    'plant_id', tests.id('plant', plant), 'interval_days', days, 'next_due_on', '2027-12-21'))
$$;

create function tests.done(n int, plant int, care_type text default 'fertilizing') returns jsonb language sql as $$
  select tests.row(tests.id('done', n), jsonb_build_object(
    'plant_id', tests.id('plant', plant), 'care_type', care_type, 'occurred_at', '2026-12-21 09:00+09',
    'recorded_on', '2026-12-21', 'recorded_zone_id', 'Asia/Seoul', 'closed_due_on', '2026-12-21',
    'due_after_on', '2027-01-04'))
$$;

-- Every answer, under a label, so a resend can be compared with what the first send got.
create table tests.answers (label text primary key, answer jsonb not null);

create function tests.send(label text, request int, table_name text, op text, base_version bigint,
                           row_data jsonb, children jsonb default null)
returns jsonb language plpgsql as $$
declare
  got jsonb := public.sync_write(tests.req(request), table_name, op, base_version, row_data, children);
begin
  insert into tests.answers values (label, got);
  return got;
end;
$$;

create function tests.answer(label text) returns jsonb language sql as $$
  select answer from tests.answers where label = $1
$$;

-- Create a row that is not on the server yet; returns the status.
create function tests.put(request int, table_name text, row_data jsonb) returns text language sql as $$
  select tests.send('put ' || request, request, table_name, 'upsert', null, row_data) ->> 'status'
$$;

-- The plant with its watering, fertilizing and repotting schedules and care completions,
-- tombstones included.
create function tests.family(p int)
returns table (tbl text, id uuid, server_version bigint, deleted_at timestamptz) language sql as $$
  select 'plants', t.id, t.server_version, t.deleted_at
    from public.plants t where t.id = tests.id('plant', p)
  union all
  select 'watering_schedules', t.id, t.server_version, t.deleted_at
    from public.watering_schedules t where t.plant_id = tests.id('plant', p)
  union all
  select 'fertilizing_schedules', t.id, t.server_version, t.deleted_at
    from public.fertilizing_schedules t where t.plant_id = tests.id('plant', p)
  union all
  select 'repotting_schedules', t.id, t.server_version, t.deleted_at
    from public.repotting_schedules t where t.plant_id = tests.id('plant', p)
  union all
  select 'care_completions', t.id, t.server_version, t.deleted_at
    from public.care_completions t where t.plant_id = tests.id('plant', p)
$$;

-- What the device knew of plant 3 when it deleted it: its three schedules (version 1) and the
-- completions C2, C3 (version 1) and C4 (a tombstone at version 2, which needs no entry).
create function tests.p3_children() returns jsonb language sql as $$
  select jsonb_build_object(
    'watering_schedules', jsonb_build_object(tests.id('plant', 3), 1),
    'fertilizing_schedules', jsonb_build_object(tests.id('plant', 3), 1),
    'repotting_schedules', jsonb_build_object(tests.id('plant', 3), 1),
    'care_completions', jsonb_build_object(tests.id('done', 2), 1, tests.id('done', 3), 1, tests.id('done', 4), 2))
$$;

grant select, insert on tests.answers to authenticated;
grant execute on all functions in schema tests to anon, authenticated, service_role;

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-0000000000f1', 'a@leafdam.test', 'authenticated', 'authenticated'),
  ('00000000-0000-4000-8000-0000000000f2', 'b@leafdam.test', 'authenticated', 'authenticated');

-- ---------------------------------------------------------------------------------------------
-- Structure.
-- ---------------------------------------------------------------------------------------------

select is(
  (select count(*)::int from pg_tables where schemaname = 'public'
     and tablename in ('fertilizing_schedules', 'repotting_schedules', 'care_completions')),
  3, 'the three new tables exist');

select results_eq(
  $$ select a.attname::text, format_type(a.atttypid, a.atttypmod), a.attnotnull, pg_get_expr(d.adbin, d.adrelid)
       from pg_attribute a left join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
      where a.attrelid = 'public.fertilizing_schedules'::regclass and a.attnum > 0 and not a.attisdropped
      order by a.attnum $$,
  $$ select a.attname::text, format_type(a.atttypid, a.atttypmod), a.attnotnull, pg_get_expr(d.adbin, d.adrelid)
       from pg_attribute a left join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
      where a.attrelid = 'public.watering_schedules'::regclass and a.attnum > 0 and not a.attisdropped
      order by a.attnum $$,
  'fertilizing_schedules has the columns of watering_schedules');

select results_eq(
  $$ select a.attname::text, format_type(a.atttypid, a.atttypmod), a.attnotnull, pg_get_expr(d.adbin, d.adrelid)
       from pg_attribute a left join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
      where a.attrelid = 'public.repotting_schedules'::regclass and a.attnum > 0 and not a.attisdropped
      order by a.attnum $$,
  $$ select a.attname::text, format_type(a.atttypid, a.atttypmod), a.attnotnull, pg_get_expr(d.adbin, d.adrelid)
       from pg_attribute a left join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
      where a.attrelid = 'public.watering_schedules'::regclass and a.attnum > 0 and not a.attisdropped
      order by a.attnum $$,
  'repotting_schedules has the columns of watering_schedules');

select results_eq(
  $$ select a.attname::text collate "default", format_type(a.atttypid, a.atttypmod), a.attnotnull
       from pg_attribute a
      where a.attrelid = 'public.care_completions'::regclass and a.attnum > 0 and not a.attisdropped
      order by a.attnum $$,
  $$ values ('id', 'uuid', true), ('user_id', 'uuid', true), ('plant_id', 'uuid', true), ('care_type', 'text', true),
            ('occurred_at', 'timestamp with time zone', true), ('recorded_on', 'date', true),
            ('recorded_zone_id', 'text', true), ('closed_due_on', 'date', true), ('due_after_on', 'date', true),
            ('canceled_at', 'timestamp with time zone', false), ('created_at', 'timestamp with time zone', true),
            ('updated_at', 'timestamp with time zone', true), ('server_version', 'bigint', true),
            ('deleted_at', 'timestamp with time zone', false), ('content_version', 'bigint', true) $$,
  'care_completions has the contract columns, and no request_id');

select results_eq(
  $$ select t, (select array_agg(c.contype::text || ' ' || pg_get_constraintdef(c.oid) order by c.contype::text || ' ' || pg_get_constraintdef(c.oid))
                  from pg_constraint c where c.conrelid = ('public.' || t)::regclass and c.contype in ('p', 'f'))
       from unnest(array['care_completions', 'fertilizing_schedules', 'repotting_schedules']) t order by t $$,
  $$ select t, (select array_agg(c.contype::text || ' ' || pg_get_constraintdef(c.oid) order by c.contype::text || ' ' || pg_get_constraintdef(c.oid))
                  from pg_constraint c where c.conrelid = 'public.watering_schedules'::regclass and c.contype in ('p', 'f'))
       from unnest(array['care_completions', 'fertilizing_schedules', 'repotting_schedules']) t order by t $$,
  'primary key (user_id, id), owner from auth.users, plant through (user_id, plant_id), as on watering_schedules');

select results_eq(
  $$ select tablename::text collate "default", indexdef from pg_indexes
      where schemaname = 'public' and tablename in ('fertilizing_schedules', 'repotting_schedules', 'care_completions')
        and indexname not like '%_pkey' order by tablename $$,
  $$ values ('care_completions', 'CREATE INDEX care_completions_plant ON public.care_completions USING btree (user_id, plant_id)'),
            ('fertilizing_schedules', 'CREATE UNIQUE INDEX fertilizing_schedules_one_live_per_plant ON public.fertilizing_schedules USING btree (user_id, plant_id) WHERE (deleted_at IS NULL)'),
            ('repotting_schedules', 'CREATE UNIQUE INDEX repotting_schedules_one_live_per_plant ON public.repotting_schedules USING btree (user_id, plant_id) WHERE (deleted_at IS NULL)') $$,
  'one live schedule per plant; completions are indexed by plant');

select results_eq(
  $$ select c.relname::text collate "default", c.relrowsecurity,
            has_table_privilege('authenticated', c.oid, 'select'),
            has_table_privilege('authenticated', c.oid, 'insert, update, delete, truncate, references, trigger'),
            has_table_privilege('anon', c.oid, 'select, insert, update, delete, truncate, references, trigger')
       from pg_class c where c.oid in ('public.fertilizing_schedules'::regclass, 'public.repotting_schedules'::regclass,
                                       'public.care_completions'::regclass)
      order by 1 $$,
  $$ values ('care_completions', true, true, false, false),
            ('fertilizing_schedules', true, true, false, false),
            ('repotting_schedules', true, true, false, false) $$,
  'row level security is on; signed-in users may only select, signed-out requests nothing');

select results_eq(
  $$ select c.relname::text collate "default", p.polname::text collate "default", p.polcmd::text, p.polroles = array['authenticated'::regrole::oid],
            pg_get_expr(p.polqual, p.polrelid) like '%auth.uid()%= user_id%session_ok()%'
       from pg_policy p join pg_class c on c.oid = p.polrelid
      where c.oid in ('public.fertilizing_schedules'::regclass, 'public.repotting_schedules'::regclass,
                      'public.care_completions'::regclass)
      order by 1, 2 $$,
  $$ values ('care_completions', 'owner_select', 'r', true, true),
            ('fertilizing_schedules', 'owner_select', 'r', true, true),
            ('repotting_schedules', 'owner_select', 'r', true, true) $$,
  'the only policy is owner_select: own rows with a live session');

select results_eq(
  $$ select c.relname::text collate "default",
            array_agg((t.tgname::text || ' ' || t.tgfoid::regproc::text) collate "default" order by t.tgname)
       from pg_trigger t join pg_class c on c.oid = t.tgrelid
      where not t.tgisinternal
        and c.oid in ('public.fertilizing_schedules'::regclass, 'public.repotting_schedules'::regclass,
                      'public.care_completions'::regclass)
      group by 1 order by 1 $$,
  $$ values ('care_completions', array['check_writer_session private.check_writer_session', 'stamp_server_columns private.stamp_server_columns']),
            ('fertilizing_schedules', array['check_writer_session private.check_writer_session', 'stamp_server_columns private.stamp_server_columns']),
            ('repotting_schedules', array['check_writer_session private.check_writer_session', 'stamp_server_columns private.stamp_server_columns']) $$,
  'the server stamps its columns and refuses writes with an ended session');

select is(
  (select prosecdef and proconfig = array['search_path=""'] from pg_proc
    where oid = 'private.sync_write(uuid,text,text,bigint,jsonb,jsonb)'::regprocedure),
  true, 'private.sync_write still runs as its owner with an empty search_path');

select is(
  array[has_function_privilege('authenticated', 'private.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute'),
        has_function_privilege('anon', 'private.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute'),
        has_function_privilege('authenticated', 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute'),
        has_function_privilege('anon', 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)', 'execute')],
  array[false, false, true, false], 'clients call only the public wrapper, signed-in only');

select is(
  (select position('perform private.refuse_ended_session();' in prosrc) between 1
            and position('return private.sync_write(request_id, table_name, op, base_version, row_data, children);' in prosrc) - 1
     from pg_proc where oid = 'public.sync_write(uuid,text,text,bigint,jsonb,jsonb)'::regprocedure),
  true, 'the public wrapper checks the session, then calls private.sync_write');

select is(
  array[has_function_privilege('authenticated', 'public.read_own_rows()', 'execute'),
        has_function_privilege('anon', 'public.read_own_rows()', 'execute'),
        has_function_privilege('authenticated', 'public.finish_withdrawal(uuid)', 'execute'),
        has_function_privilege('anon', 'public.finish_withdrawal(uuid)', 'execute'),
        has_function_privilege('service_role', 'public.finish_withdrawal(uuid)', 'execute')],
  array[true, false, false, false, true],
  'read_own_rows is for signed-in users, finish_withdrawal for the service key only');

-- ---------------------------------------------------------------------------------------------
-- Writes through rpc/sync_write: versions, conflicts, checks, resends.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-0000000000f1');

select is(
  array[tests.put(1, 'plants', tests.plant(1)), tests.put(2, 'plants', tests.plant(2, '고무나무'))],
  array['applied', 'applied'], 'A has plants P1 and P2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'interval_days')::int, a->'row'->>'next_due_on',
            a->'row'->>'id' = tests.id('plant', 1)::text
       from tests.send('create F1', 10, 'fertilizing_schedules', 'upsert', null, tests.fert(1, 14)) a $$,
  $$ values ('applied', 1, 14, '2027-01-04', true) $$,
  'a fertilizing schedule for P1, with P1''s id, applies at version 1');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'interval_days')::int
       from tests.send('edit F1', 11, 'fertilizing_schedules', 'upsert', 1,
                       tests.row(tests.id('plant', 1), '{"interval_days": 10, "next_due_on": "2026-12-31"}')) a $$,
  $$ values ('applied', 2, 10) $$,
  'a change on the version the device saw applies at version 2');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int,
            a->'row' = (select to_jsonb(t) from public.fertilizing_schedules t where t.id = tests.id('plant', 1))
       from tests.send('stale F1', 12, 'fertilizing_schedules', 'upsert', 1,
                       tests.row(tests.id('plant', 1), '{"interval_days": 21}')) a $$,
  $$ values ('conflict', 2, true) $$,
  'a change on a stale version is a conflict that returns the server''s row and version');

select results_eq(
  $$ select interval_days, server_version from public.fertilizing_schedules where id = tests.id('plant', 1) $$,
  $$ values (10, 2::bigint) $$,
  'the conflict changed nothing');

select throws_ok(
  $$ select public.sync_write(tests.req(13), 'fertilizing_schedules', 'upsert', null, tests.fert(1, 7, tests.id('fert', 1))) $$,
  '23505', 'duplicate key value violates unique constraint "fertilizing_schedules_one_live_per_plant"',
  'a second live fertilizing schedule for P1 under another id is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(14), 'fertilizing_schedules', 'upsert', null, tests.fert(2, 366)) $$,
  '23514', null, 'a fertilizing interval of 366 days is refused');

select results_eq(
  $$ select a->>'status', (a->'row'->>'interval_days')::int
       from tests.send('create R1', 15, 'repotting_schedules', 'upsert', null, tests.repot(1, 1095)) a $$,
  $$ values ('applied', 1095) $$,
  'a repotting interval of 1095 days is accepted');

select throws_ok(
  $$ select public.sync_write(tests.req(16), 'repotting_schedules', 'upsert', null, tests.repot(2, 1096)) $$,
  '23514', null, 'a repotting interval of 1096 days is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(17), 'repotting_schedules', 'upsert', null, tests.repot(1, 30, tests.id('repot', 1))) $$,
  '23505', 'duplicate key value violates unique constraint "repotting_schedules_one_live_per_plant"',
  'a second live repotting schedule for P1 under another id is refused');

select throws_ok(
  $$ select public.sync_write(tests.req(18), 'care_completions', 'upsert', null, tests.done(9, 1, 'watering')) $$,
  '23514', null, 'a care completion of type watering is refused');

select results_eq(
  $$ select tests.put(19, 'fertilizing_schedules', tests.fert(2, 30, tests.id('fert', 2))),
            tests.send('delete F2', 20, 'fertilizing_schedules', 'delete', 1, tests.row(tests.id('fert', 2))) ->> 'status' $$,
  $$ values ('applied', 'applied') $$,
  'P2 gets a fertilizing schedule under another id, which is then deleted');

select is(
  tests.put(21, 'fertilizing_schedules', tests.fert(2, 30)), 'applied',
  'with that one a tombstone, a new live fertilizing schedule for P2 applies');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'care_type', a->'row'->>'canceled_at',
            a->'row'->>'recorded_zone_id', a->'row'->>'due_after_on'
       from tests.send('create C1', 22, 'care_completions', 'upsert', null, tests.done(1, 1)) a $$,
  $$ values ('applied', 1, 'fertilizing', null::text, 'Asia/Seoul', '2027-01-04') $$,
  'a fertilizing completion of P1 applies at version 1');

select is(
  tests.send('create C1 again', 22, 'care_completions', 'upsert', null, tests.done(1, 1)),
  tests.answer('create C1'),
  'the same completion resent with the same request_id gets the first answer');

select is((select count(*)::int from public.care_completions where id = tests.id('done', 1)), 1,
  'the resend added no second completion');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'canceled_at')::timestamptz
       from tests.send('cancel C1', 23, 'care_completions', 'upsert', 1,
                       tests.row(tests.id('done', 1), '{"canceled_at": "2026-12-21 10:00+09"}')) a $$,
  $$ values ('applied', 2, '2026-12-21 10:00+09'::timestamptz) $$,
  'canceling the completion is a change at version 2');

-- ---------------------------------------------------------------------------------------------
-- Reads: rpc/read_own_rows, own rows only.
-- ---------------------------------------------------------------------------------------------

select is(
  (select array_agg(k order by k) from jsonb_object_keys(public.read_own_rows()) k),
  array['care_completions', 'care_events', 'fertilizing_schedules', 'growth_photos', 'growth_records', 'plants',
        'repotting_schedules', 'watering_schedules'],
  'read_own_rows has the three new keys next to the five it had');

select results_eq(
  $$ select k, v from jsonb_each(public.read_own_rows()) as kv(k, v)
      where k in ('care_completions', 'fertilizing_schedules', 'repotting_schedules') order by k $$,
  $$ select 'care_completions', (select jsonb_agg(to_jsonb(t) order by t.id) from public.care_completions t)
     union all
     select 'fertilizing_schedules', (select jsonb_agg(to_jsonb(t) order by t.id) from public.fertilizing_schedules t)
     union all
     select 'repotting_schedules', (select jsonb_agg(to_jsonb(t) order by t.id) from public.repotting_schedules t) $$,
  'A reads every own row of the new tables as stored, ordered by id');

select is(
  (select count(*)::int from jsonb_array_elements(public.read_own_rows() -> 'fertilizing_schedules') e
    where e->>'id' = tests.id('fert', 2)::text and e->>'deleted_at' is not null),
  1, 'the tombstoned fertilizing schedule is listed too');

select tests.act_as('00000000-0000-4000-8000-0000000000f2');

select results_eq(
  $$ select k, v from jsonb_each(public.read_own_rows()) as kv(k, v)
      where k in ('care_completions', 'fertilizing_schedules', 'repotting_schedules') order by k $$,
  $$ values ('care_completions', '[]'::jsonb), ('fertilizing_schedules', '[]'::jsonb), ('repotting_schedules', '[]'::jsonb) $$,
  'B reads none of A''s schedules or completions');

select results_eq(
  $$ select (select count(*)::int from public.fertilizing_schedules), (select count(*)::int from public.repotting_schedules),
            (select count(*)::int from public.care_completions where id = tests.id('done', 1)) $$,
  $$ values (0, 0, 0) $$,
  'B''s direct reads find none of A''s rows, even knowing their ids');

select is(
  array[tests.put(30, 'plants', tests.plant(9, '스투키')), tests.put(31, 'fertilizing_schedules', tests.fert(9)),
        tests.put(32, 'repotting_schedules', tests.repot(9)), tests.put(33, 'care_completions', tests.done(9, 9, 'repotting'))],
  array_fill('applied'::text, array[4]), 'B writes its own plant, schedules and completion');

select results_eq(
  $$ select k, (select array_agg(distinct e->>'user_id') from jsonb_array_elements(v) e)
       from jsonb_each(public.read_own_rows()) as kv(k, v)
      where k in ('care_completions', 'fertilizing_schedules', 'repotting_schedules') order by k $$,
  $$ values ('care_completions', array['00000000-0000-4000-8000-0000000000f2']),
            ('fertilizing_schedules', array['00000000-0000-4000-8000-0000000000f2']),
            ('repotting_schedules', array['00000000-0000-4000-8000-0000000000f2']) $$,
  'B reads only B''s rows');

select throws_ok(
  $$ select public.sync_write(tests.req(34), 'care_completions', 'upsert', null,
                              '{"id": "f4000000-0000-4000-8000-000000000001", "user_id": "00000000-0000-4000-8000-0000000000f1",
                                "care_type": "repotting"}') $$,
  '42501', 'permission denied', 'B cannot write a completion owned by A');

-- ---------------------------------------------------------------------------------------------
-- An ended session (no row in auth.sessions) is refused, resends included.
-- ---------------------------------------------------------------------------------------------

select tests.as_session('00000000-0000-4000-8000-0000000000f1', '5e550000-0000-4000-8000-00000000dead');

select throws_ok(
  $$ select public.sync_write(tests.req(40), 'fertilizing_schedules', 'upsert', 2, tests.fert(1, 5)) $$,
  'PT401', 'session_revoked', 'rpc/sync_write refuses a fertilizing schedule write of an ended session');

select throws_ok(
  $$ select public.sync_write(tests.req(41), 'repotting_schedules', 'upsert', 1, tests.repot(1, 400)) $$,
  'PT401', 'session_revoked', 'rpc/sync_write refuses a repotting schedule write of an ended session');

select throws_ok(
  $$ select public.sync_write(tests.req(22), 'care_completions', 'upsert', null, tests.done(1, 1)) $$,
  'PT401', 'session_revoked', 'even a completion resend, which would return the stored answer');

select results_eq(
  $$ select (select count(*)::int from public.fertilizing_schedules), (select count(*)::int from public.repotting_schedules),
            (select count(*)::int from public.care_completions), public.read_own_rows() -> 'care_completions' $$,
  $$ values (0, 0, 0, '[]'::jsonb) $$,
  'owner_select shows an ended session none of its rows');

-- ---------------------------------------------------------------------------------------------
-- Plant P3: watering, fertilizing and repotting schedules, completions C2, C3 and C4; C4 was
-- deleted on its own a day before the plant is.
-- ---------------------------------------------------------------------------------------------

select tests.act_as('00000000-0000-4000-8000-0000000000f1');

select is(
  array[tests.put(50, 'plants', tests.plant(3, '알로에')),
        tests.put(51, 'watering_schedules', tests.water(3)),
        tests.put(52, 'fertilizing_schedules', tests.fert(3)),
        tests.put(53, 'repotting_schedules', tests.repot(3)),
        tests.put(54, 'care_completions', tests.done(2, 3)),
        tests.put(55, 'care_completions', tests.done(3, 3, 'repotting')),
        tests.put(56, 'care_completions', tests.done(4, 3))],
  array_fill('applied'::text, array[7]),
  'P3, its three schedules and completions C2, C3, C4 are on the server at version 1');

select is(
  tests.send('delete C4', 57, 'care_completions', 'delete', 1, tests.row(tests.id('done', 4))) ->> 'status',
  'applied', 'C4 is deleted on its own');

-- The day before: C4's tombstone gets an earlier deleted_at (the trigger would stamp now()).
reset role;
alter table public.care_completions disable trigger stamp_server_columns;
update public.care_completions set deleted_at = now() - interval '1 day' where id = tests.id('done', 4);
alter table public.care_completions enable trigger stamp_server_columns;
select tests.act_as('00000000-0000-4000-8000-0000000000f1');

select is(
  (select deleted_at < now() from public.care_completions where id = tests.id('done', 4)), true,
  'C4''s tombstone is older than the plant delete to come');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is null,
            (select array_agg(k order by k) from jsonb_object_keys(a->'children') k),
            jsonb_array_length(a->'children'->'watering_schedules'),
            jsonb_array_length(a->'children'->'fertilizing_schedules'),
            jsonb_array_length(a->'children'->'repotting_schedules'),
            jsonb_array_length(a->'children'->'care_completions'),
            jsonb_array_length(a->'children'->'care_events')
       from tests.send('P3 without children', 58, 'plants', 'delete', 1, tests.row(tests.id('plant', 3))) a $$,
  $$ values ('conflict', 1, true,
             array['care_completions', 'care_events', 'fertilizing_schedules', 'growth_records', 'repotting_schedules',
                   'watering_schedules'],
             1, 1, 1, 2, 0) $$,
  'deleting P3 without children is a conflict listing the live rows under the new keys (C4, a tombstone, not)');

select results_eq(
  $$ select a->'children'->'fertilizing_schedules' = (select jsonb_agg(to_jsonb(t)) from public.fertilizing_schedules t
                                                       where t.plant_id = tests.id('plant', 3)),
            a->'children'->'repotting_schedules' = (select jsonb_agg(to_jsonb(t)) from public.repotting_schedules t
                                                     where t.plant_id = tests.id('plant', 3)),
            a->'children'->'care_completions' = (select jsonb_agg(to_jsonb(t) order by t.id) from public.care_completions t
                                                  where t.plant_id = tests.id('plant', 3) and t.deleted_at is null)
       from tests.answer('P3 without children') a $$,
  $$ values (true, true, true) $$,
  'the listed schedules and completions are the rows as the server stores them');

select results_eq(
  $$ select a->>'status', (select array_agg(c->>'id' order by c->>'id') from jsonb_array_elements(a->'children'->'care_completions') c)
       from tests.send('P3 without C3', 59, 'plants', 'delete', 1, tests.row(tests.id('plant', 3)),
                       tests.p3_children() #- array['care_completions', tests.id('done', 3)::text]) a $$,
  $$ values ('conflict', array[tests.id('done', 2)::text, tests.id('done', 3)::text]) $$,
  'children that leave out the live completion C3 are a conflict listing the live completions');

select results_eq(
  $$ select a->>'status', (select array_agg(c->>'id') from jsonb_array_elements(a->'children'->'fertilizing_schedules') c)
       from tests.send('P3 without its fertilizing schedule', 60, 'plants', 'delete', 1, tests.row(tests.id('plant', 3)),
                       tests.p3_children() - 'fertilizing_schedules') a $$,
  $$ values ('conflict', array[tests.id('plant', 3)::text]) $$,
  'children that leave out the live fertilizing schedule are a conflict listing it');

select results_eq(
  $$ select count(*)::int, count(*) filter (where deleted_at is null)::int, sum(server_version)::int from tests.family(3) $$,
  $$ values (7, 6, 8) $$,
  'the conflicts wrote nothing: only C4 is a tombstone, no version moved');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null, a ? 'children'
       from tests.send('delete P3', 61, 'plants', 'delete', 1, tests.row(tests.id('plant', 3)), tests.p3_children()) a $$,
  $$ values ('applied', 2, true, false) $$,
  'deleting P3 with all its live children applies at version 2');

select results_eq(
  $$ select tbl, id, server_version, deleted_at is not null from tests.family(3) order by tbl, id $$,
  $$ values ('care_completions', tests.id('done', 2), 2::bigint, true),
            ('care_completions', tests.id('done', 3), 2::bigint, true),
            ('care_completions', tests.id('done', 4), 2::bigint, true),
            ('fertilizing_schedules', tests.id('plant', 3), 2::bigint, true),
            ('plants', tests.id('plant', 3), 2::bigint, true),
            ('repotting_schedules', tests.id('plant', 3), 2::bigint, true),
            ('watering_schedules', tests.id('plant', 3), 2::bigint, true) $$,
  'P3, its schedules and live completions are tombstones one version up; C4 kept its version');

select results_eq(
  $$ select count(distinct f.deleted_at)::int,
            bool_and(f.deleted_at = (select p.deleted_at from public.plants p where p.id = tests.id('plant', 3))),
            (select deleted_at < now() from public.care_completions where id = tests.id('done', 4))
       from tests.family(3) f where f.id <> tests.id('done', 4) $$,
  $$ values (1, true, true) $$,
  'everything deleted with P3 has the plant''s deleted_at; C4 kept its earlier one');

select results_eq(
  $$ select a->>'status', jsonb_typeof(a->'server_version'), jsonb_typeof(a->'row'), a->'plant'->>'id',
            a->'plant'->>'deleted_at' is not null
       from tests.send('C5 under P3', 62, 'care_completions', 'upsert', null, tests.done(5, 3)) a $$,
  $$ values ('conflict', 'null', 'null', tests.id('plant', 3)::text, true) $$,
  'a new completion for the deleted P3 is a conflict with no row and the plant''s tombstone');

select is(
  (select count(*)::int from public.care_completions where id = tests.id('done', 5)), 0,
  'the refused completion was not created');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'plant'->>'id'
       from tests.send('edit repotting under P3', 63, 'repotting_schedules', 'upsert', 2,
                       tests.row(tests.id('plant', 3), '{"interval_days": 400}')) a $$,
  $$ values ('conflict', 2, tests.id('plant', 3)::text) $$,
  'a change of P3''s repotting schedule, even on its tombstone''s version, is a conflict with the plant');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at'
       from tests.send('revive P3', 64, 'plants', 'upsert', 2, tests.row(tests.id('plant', 3), '{"name": "알로에 베라"}')) a $$,
  $$ values ('applied', 3, null::text) $$,
  'an upsert on P3''s tombstone version brings it back at version 3');

select results_eq(
  $$ select tbl, id, server_version, deleted_at is null from tests.family(3) order by tbl, id $$,
  $$ values ('care_completions', tests.id('done', 2), 3::bigint, true),
            ('care_completions', tests.id('done', 3), 3::bigint, true),
            ('care_completions', tests.id('done', 4), 2::bigint, false),
            ('fertilizing_schedules', tests.id('plant', 3), 3::bigint, true),
            ('plants', tests.id('plant', 3), 3::bigint, true),
            ('repotting_schedules', tests.id('plant', 3), 3::bigint, true),
            ('watering_schedules', tests.id('plant', 3), 3::bigint, true) $$,
  'what was deleted with P3 is live again one version up; C4, deleted on its own before, stays a tombstone');

-- content_version (CF-1 against CF-3): the deletion and the return raised the server_version of
-- everything under P3 and changed no value, so each row keeps the content_version of its last
-- change. The plant itself came back renamed.
select results_eq(
  $$ select (select content_version from public.plants where id = tests.id('plant', 3)),
            (select content_version from public.watering_schedules where id = tests.id('plant', 3)),
            (select content_version from public.fertilizing_schedules where id = tests.id('plant', 3)),
            (select content_version from public.repotting_schedules where id = tests.id('plant', 3)),
            (select array_agg(content_version order by id) from public.care_completions where plant_id = tests.id('plant', 3)) $$,
  $$ values (3::bigint, 1::bigint, 1::bigint, 1::bigint, array[1, 1, 1]::bigint[]) $$,
  'deleting P3 and bringing it back left content_version 1 on every row under it; the renamed plant has 3');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'content_version')::int, (a->'row'->>'interval_days')::int
       from tests.send('repot 400 on 1', 65, 'repotting_schedules', 'upsert', 1, tests.repot(3, 400)) a $$,
  $$ values ('applied', 4, 4, 400) $$,
  'a repotting change made on version 1, before P3 was deleted and brought back, applies: nobody changed the schedule (CF-3)');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'interval_days')::int
       from tests.send('repot 500 on 3', 66, 'repotting_schedules', 'upsert', 3, tests.repot(3, 500)) a $$,
  $$ values ('conflict', 4, 400) $$,
  'another change made on version 3, before that one, is a conflict with it (CF-1)');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'content_version')::int
       from tests.send('fert unchanged', 67, 'fertilizing_schedules', 'upsert', 1, tests.fert(3)) a $$,
  $$ values ('applied', 4, 1) $$,
  'a write of the values the fertilizing schedule already has raises server_version and keeps content_version');

select is(
  tests.send('fert ahead', 68, 'fertilizing_schedules', 'upsert', 5, tests.fert(3, 20)) ->> 'status',
  'conflict', 'a base_version above the row''s server_version is a conflict');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'content_version')::int
       from tests.send('fert 20', 69, 'fertilizing_schedules', 'upsert', 1,
                       tests.fert(3, 20) || '{"content_version": 99}') a $$,
  $$ values ('applied', 5, 5) $$,
  'a changed value moves content_version to the new server_version; a content_version in row_data is ignored');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, a->'row'->>'deleted_at' is not null
       from tests.send('C4 on 1', 72, 'care_completions', 'upsert', 1, tests.done(4, 3)) a $$,
  $$ values ('conflict', 2, true) $$,
  'a change of C4 made before C4 was deleted on its own still meets its tombstone (CF-2): a tombstone takes only its exact version');

select results_eq(
  $$ select a->>'status', (select array_agg(c->>'id') from jsonb_array_elements(a->'children'->'repotting_schedules') c)
       from tests.send('delete P3 on old children', 73, 'plants', 'delete', 3, tests.row(tests.id('plant', 3)),
                       tests.p3_children()) a $$,
  $$ values ('conflict', array[tests.id('plant', 3)::text]) $$,
  'deleting P3 naming its schedules at version 1 is a conflict: the fertilizing and repotting schedules changed since');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int
       from tests.send('delete P3 again', 74, 'plants', 'delete', 3, tests.row(tests.id('plant', 3)),
                       tests.p3_children() || jsonb_build_object(
                         'fertilizing_schedules', jsonb_build_object(tests.id('plant', 3), 5),
                         'repotting_schedules', jsonb_build_object(tests.id('plant', 3), 4))) a $$,
  $$ values ('applied', 4) $$,
  'with the changed schedules at their versions it applies; the watering schedule and completions, only deleted and brought back since version 1, are named at 1');

-- The plant row follows the same rule: brought back with the values it had, it keeps its
-- content_version, and a rename made before that deletion applies.
select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'content_version')::int
       from tests.send('revive P3 unchanged', 75, 'plants', 'upsert', 4,
                       tests.row(tests.id('plant', 3), '{"name": "알로에 베라"}')) a $$,
  $$ values ('applied', 5, 3) $$,
  'P3 brought back with the name it had is version 5 and keeps content_version 3');

select results_eq(
  $$ select a->>'status', (a->>'server_version')::int, (a->'row'->>'content_version')::int, a->'row'->>'name'
       from tests.send('rename P3 on 3', 76, 'plants', 'upsert', 3,
                       tests.row(tests.id('plant', 3), '{"name": "알로에 큰 화분"}')) a $$,
  $$ values ('applied', 6, 6, '알로에 큰 화분') $$,
  'a rename of P3 made on version 3, before it was deleted and brought back unchanged, applies (CF-3)');

-- ---------------------------------------------------------------------------------------------
-- children takes the new tables and nothing else.
-- ---------------------------------------------------------------------------------------------

select throws_ok(
  $$ select public.sync_write(tests.req(70), 'plants', 'delete', 3, tests.row(tests.id('plant', 3)), '{"growth_photos": {}}') $$,
  '22023',
  'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'a table other than the six child tables is refused, with a message naming them');

select throws_ok(
  $$ select public.sync_write(tests.req(71), 'plants', 'delete', 3, tests.row(tests.id('plant', 3)),
                              jsonb_build_object('care_completions', jsonb_build_object(tests.id('done', 2), 1.5))) $$,
  '22023',
  'children must map watering_schedules, care_events, growth_records, fertilizing_schedules, repotting_schedules and care_completions to {id: server_version}',
  'a care_completions version that is not a whole number is refused');

-- ---------------------------------------------------------------------------------------------
-- Finishing B's withdrawal deletes B's new rows, children before plants, and leaves A's.
-- ---------------------------------------------------------------------------------------------

reset role;
insert into private.withdrawals (user_id) values ('00000000-0000-4000-8000-0000000000f2');
select tests.as_role('service_role');

select is(public.finish_withdrawal('00000000-0000-4000-8000-0000000000f2') ->> 'status', 'records_deleted',
  'finish_withdrawal deletes B''s records');

reset role;

select results_eq(
  $$ select (select count(*)::int from public.fertilizing_schedules where user_id = '00000000-0000-4000-8000-0000000000f2'),
            (select count(*)::int from public.repotting_schedules where user_id = '00000000-0000-4000-8000-0000000000f2'),
            (select count(*)::int from public.care_completions where user_id = '00000000-0000-4000-8000-0000000000f2'),
            (select count(*)::int from public.plants where user_id = '00000000-0000-4000-8000-0000000000f2'),
            (select count(*)::int from public.fertilizing_schedules where user_id = '00000000-0000-4000-8000-0000000000f1'),
            (select count(*)::int from public.repotting_schedules where user_id = '00000000-0000-4000-8000-0000000000f1'),
            (select count(*)::int from public.care_completions where user_id = '00000000-0000-4000-8000-0000000000f1') $$,
  $$ values (0, 0, 0, 0, 4, 2, 4) $$,
  'no schedule, completion or plant of B is left; A''s stay');

select * from finish();
rollback;
