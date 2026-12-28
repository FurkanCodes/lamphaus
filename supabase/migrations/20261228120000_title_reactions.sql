-- Title reactions ("Loved it", "Not for me") per profile, for For You
-- (SHR-PROD-20). They sync exactly like library_entries: stamped with the
-- account's change number, signalled, and tombstoned on delete.
--
-- Additive: app versions that do not know reactions ignore the new pull
-- field and the new tombstone collection.

create table public.title_reactions (
  user_id uuid not null references auth.users(id) on delete cascade,
  profile_id uuid not null references public.profiles(id) on delete cascade,
  media_key text not null,
  preview jsonb not null,
  reaction text not null check (reaction in ('LOVED', 'NOT_FOR_ME')),
  updated_at_epoch_millis bigint not null default 0,
  sync_seq bigint not null default 0,
  primary key (profile_id, media_key)
);
create index title_reactions_user_sync_idx on public.title_reactions (user_id, sync_seq);

alter table public.title_reactions enable row level security;
revoke all on public.title_reactions from anon;
grant select, insert, update, delete on public.title_reactions to authenticated;
grant all on public.title_reactions to service_role;

-- The profile must be the caller's too: the foreign key alone would accept
-- another account's profile id.
create policy owners_manage_reactions on public.title_reactions
  for all to authenticated
  using (user_id = (select auth.uid()) and (select public.caller_user_exists()))
  with check (
    user_id = (select auth.uid())
    and (select public.caller_user_exists())
    and exists (
      select 1 from public.profiles p
       where p.id = profile_id and p.user_id = (select auth.uid())
    )
  );

alter table public.sync_tombstones drop constraint sync_tombstones_collection_check;
alter table public.sync_tombstones add constraint sync_tombstones_collection_check
  check (collection in ('library', 'progress', 'artwork_override', 'reaction'));

create trigger title_reactions_sync_stamp
  before insert or update on public.title_reactions
  for each row execute function public.sync_stamp_row();
create trigger title_reactions_sync_signal_insert
  after insert on public.title_reactions
  for each row execute function public.sync_signal_change();
create trigger title_reactions_sync_signal_update
  after update on public.title_reactions
  for each row when (old.* is distinct from new.*) execute function public.sync_signal_change();
create trigger title_reactions_sync_deletion
  after delete on public.title_reactions
  for each row execute function public.sync_record_deletion('reaction', 'media_key');

-- Unchanged from 20261010180100_provider_change_signal.sql except reactions.
create or replace function public.pull_sync_changes(
  p_since bigint,
  p_all_overrides boolean default false
)
returns jsonb
language sql
stable
security definer
set search_path = ''
as $$
  with me as (
    select (select auth.uid()) as uid
     where (select public.caller_user_exists())
  ),
  clock as (
    select coalesce(c.seq, 0) as seq,
           coalesce(c.tombstone_floor, 0) as floor,
           coalesce(c.providers_seq, 0) as providers_seq
      from me left join public.sync_clock c on c.user_id = me.uid
  ),
  mode as (
    select (p_since <= 0 or p_since < clock.floor or p_since > clock.seq) as is_full
      from clock
  )
  select jsonb_build_object(
    'cursor', clock.seq,
    'full', mode.is_full,
    'profile_count', (select count(*) from public.profiles p where p.user_id = me.uid),
    'has_settings', exists (select 1 from public.user_settings s where s.user_id = me.uid),
    'providers_changed', (mode.is_full or clock.providers_seq > p_since),
    'profiles', coalesce((
      select jsonb_agg(to_jsonb(p) - 'sync_seq' order by p.sync_seq)
        from public.profiles p
       where p.user_id = me.uid and (mode.is_full or p.sync_seq > p_since)
    ), '[]'::jsonb),
    'library', coalesce((
      select jsonb_agg(to_jsonb(l) - 'sync_seq' order by l.sync_seq)
        from public.library_entries l
       where l.user_id = me.uid and (mode.is_full or l.sync_seq > p_since)
    ), '[]'::jsonb),
    'progress', coalesce((
      select jsonb_agg(to_jsonb(w) - 'sync_seq' order by w.sync_seq)
        from public.watch_progress w
       where w.user_id = me.uid and (mode.is_full or w.sync_seq > p_since)
    ), '[]'::jsonb),
    'reactions', coalesce((
      select jsonb_agg(to_jsonb(r) - 'sync_seq' order by r.sync_seq)
        from public.title_reactions r
       where r.user_id = me.uid and (mode.is_full or r.sync_seq > p_since)
    ), '[]'::jsonb),
    'settings', (
      select to_jsonb(s) - 'sync_seq'
        from public.user_settings s
       where s.user_id = me.uid and (mode.is_full or s.sync_seq > p_since)
    ),
    'overrides_complete', (mode.is_full or p_all_overrides),
    'overrides', coalesce((
      select jsonb_agg(to_jsonb(o) - 'sync_seq' - 'user_id' order by o.sync_seq)
        from public.media_artwork_overrides o
       where o.user_id = me.uid and (mode.is_full or p_all_overrides or o.sync_seq > p_since)
    ), '[]'::jsonb),
    'deleted', case when mode.is_full then '[]'::jsonb else coalesce((
      select jsonb_agg(
               jsonb_build_object('c', t.collection, 'p', t.profile_id, 'k', t.item_key)
               order by t.sync_seq
             )
        from public.sync_tombstones t
       where t.user_id = me.uid and t.sync_seq > p_since
    ), '[]'::jsonb) end
  )
  from me, clock, mode;
$$;

revoke execute on function public.pull_sync_changes(bigint, boolean) from anon, public;
grant execute on function public.pull_sync_changes(bigint, boolean) to authenticated;
