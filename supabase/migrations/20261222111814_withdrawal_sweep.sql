-- Finishing waiting withdrawals on a schedule. See docs/withdrawal.md and docs/supabase-hosted.md.
--
-- The request carries a secret of its own (the function's WITHDRAWAL_SWEEP_SECRET), not a project
-- API key. pg_net keeps a waiting request with its headers in net.http_request_queue, any role that
-- can log in to the database can read that table, and a project cannot change its grants
-- (supabase_admin owns it).

create extension if not exists pg_net with schema extensions;
create extension if not exists pg_cron with schema pg_catalog;

create function private.sweep_withdrawals(even_if_none_wait boolean default false) returns bigint
language plpgsql
set search_path = ''
as $$
declare
  target text;
  secret text;
begin
  if not even_if_none_wait and not exists (select from private.withdrawals) then
    return null;
  end if;
  select s.decrypted_secret into target from vault.decrypted_secrets s where s.name = 'leafdam_delete_account_url';
  select s.decrypted_secret into secret from vault.decrypted_secrets s where s.name = 'leafdam_withdrawal_sweep_secret';
  if target is null or secret is null then
    return null;
  end if;
  return net.http_post(
    url := target,
    headers := jsonb_build_object('Content-Type', 'application/json', 'Authorization', 'Bearer ' || secret),
    body := '{}'::jsonb,
    timeout_milliseconds := 60000
  );
end;
$$;

create function private.configure_withdrawal_sweep(
  delete_account_url text,
  sweep_secret text,
  schedule text default '*/10 * * * *'
) returns void
language plpgsql
set search_path = ''
as $$
declare
  entry record;
  existing uuid;
begin
  if coalesce(delete_account_url, '') !~ '^https?://' or length(coalesce(sweep_secret, '')) < 32 then
    raise exception 'a delete-account URL and a sweep secret of 32 characters or more are required'
      using errcode = '22023';
  end if;
  for entry in
    select * from (values ('leafdam_delete_account_url', delete_account_url),
                          ('leafdam_withdrawal_sweep_secret', sweep_secret)) as v(name, value)
  loop
    select s.id into existing from vault.secrets s where s.name = entry.name;
    if existing is null then
      perform vault.create_secret(entry.value, entry.name);
    else
      perform vault.update_secret(existing, entry.value);
    end if;
  end loop;
  perform cron.schedule('leafdam-finish-withdrawals', schedule, 'select private.sweep_withdrawals()');
  -- pg_cron logs every run and never trims the log itself.
  perform cron.schedule('leafdam-trim-cron-log', '17 3 * * *',
                        'delete from cron.job_run_details where end_time < now() - interval ''7 days''');
end;
$$;

revoke all on function private.sweep_withdrawals(boolean), private.configure_withdrawal_sweep(text, text, text)
  from public, anon, authenticated, service_role;
