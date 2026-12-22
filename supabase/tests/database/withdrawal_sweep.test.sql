-- Everything here rolls back, so no request leaves the database.
begin;
create extension if not exists pgtap with schema extensions;
select plan(19);

select is((select count(*) from pg_extension where extname in ('pg_cron', 'pg_net')), 2::bigint,
          'structure: pg_cron and pg_net are installed');
select is(
  array[has_function_privilege('anon', 'private.sweep_withdrawals(boolean)', 'execute'),
        has_function_privilege('authenticated', 'private.sweep_withdrawals(boolean)', 'execute'),
        has_function_privilege('service_role', 'private.sweep_withdrawals(boolean)', 'execute'),
        has_function_privilege('anon', 'private.configure_withdrawal_sweep(text, text, text)', 'execute'),
        has_function_privilege('authenticated', 'private.configure_withdrawal_sweep(text, text, text)', 'execute'),
        has_function_privilege('service_role', 'private.configure_withdrawal_sweep(text, text, text)', 'execute')],
  array[false, false, false, false, false, false],
  'structure: no API role can run the sweep or configure it');
select is((select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace
            where n.nspname = 'public' and p.proname like '%sweep%'), 0::bigint,
          'structure: the Data API schema has no sweep function');

select is((select count(*) from cron.job where jobname like 'leafdam-%'), 0::bigint, 'not configured: no job');
select is((select count(*) from vault.secrets where name like 'leafdam_%'), 0::bigint, 'not configured: no Vault entry');

insert into auth.users (id, email, aud, role) values
  ('00000000-0000-4000-8000-00000000000a', 'a@leafdam.test', 'authenticated', 'authenticated');
insert into private.withdrawals (user_id) values ('00000000-0000-4000-8000-00000000000a');

select is(private.sweep_withdrawals(), null, 'not configured: the sweep sends nothing while a withdrawal waits');
select is(private.sweep_withdrawals(true), null, 'not configured: nor when forced');
select is((select count(*) from net.http_request_queue), 0::bigint, 'not configured: no request is queued');

select throws_ok($$ select private.configure_withdrawal_sweep('kong:8000/functions/v1/delete-account', repeat('s', 32)) $$,
                 '22023', null, 'configure: a URL without http(s) is refused');
select throws_ok($$ select private.configure_withdrawal_sweep('https://leafdam.test/functions/v1/delete-account', repeat('s', 31)) $$,
                 '22023', null, 'configure: a secret shorter than 32 characters is refused');
select is((select count(*) from cron.job where jobname like 'leafdam-%') + (select count(*) from vault.secrets where name like 'leafdam_%'),
          0::bigint, 'configure: a refused call stores and schedules nothing');

select private.configure_withdrawal_sweep('https://first.leafdam.test/functions/v1/delete-account', repeat('1', 32));
select is(
  (select array_agg(jobname || ' | ' || schedule || ' | ' || command order by jobname) from cron.job),
  array['leafdam-finish-withdrawals | */10 * * * * | select private.sweep_withdrawals()',
        'leafdam-trim-cron-log | 17 3 * * * | delete from cron.job_run_details where end_time < now() - interval ''7 days'''],
  'configure: the sweep runs every 10 minutes and the job log is trimmed daily');

select private.configure_withdrawal_sweep('https://leafdam.test/functions/v1/delete-account', repeat('2', 32), '*/5 * * * *');
select is(
  (select array_agg(name || ' = ' || decrypted_secret order by name) from vault.decrypted_secrets where name like 'leafdam_%'),
  array['leafdam_delete_account_url = https://leafdam.test/functions/v1/delete-account',
        'leafdam_withdrawal_sweep_secret = ' || repeat('2', 32)],
  'configure again: one Vault entry per name, with the new values');
select is(
  (select array_agg(jobname || ' | ' || schedule order by jobname) from cron.job),
  array['leafdam-finish-withdrawals | */5 * * * *', 'leafdam-trim-cron-log | 17 3 * * *'],
  'configure again: still two jobs, with the new schedule');
select is((select count(*) from vault.secrets s where s.name like 'leafdam_%' and s.secret like '%' || repeat('2', 32) || '%'),
          0::bigint, 'configure: Vault stores the secret encrypted');

select isnt(private.sweep_withdrawals(), null, 'configured: the sweep queues a request while a withdrawal waits');
select is(
  (select array_agg(method || ' ' || url || ' ' || (headers ->> 'Authorization') || ' apikey:' || coalesce(headers ->> 'apikey', 'none'))
     from net.http_request_queue),
  array['POST https://leafdam.test/functions/v1/delete-account Bearer ' || repeat('2', 32) || ' apikey:none'],
  'configured: it posts to the function with the sweep secret and no project API key');

delete from private.withdrawals;
select is(private.sweep_withdrawals(), null, 'configured: with nothing waiting the sweep sends nothing');
select isnt(private.sweep_withdrawals(true), null, 'configured: a forced sweep posts although nothing waits');

select * from finish();
rollback;
