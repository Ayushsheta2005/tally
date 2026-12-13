-- Tally schema. Money is always BIGINT minor units + a 3-letter lowercase currency.
-- Postings are signed: debit > 0, credit < 0. A journal entry is balanced when its
-- postings sum to 0 per currency (enforced at COMMIT by a deferred constraint trigger).

create table merchants (
    id          text primary key,
    name        text not null,
    created_at  timestamptz not null default now()
);

create table api_keys (
    id           text primary key,
    merchant_id  text references merchants(id),
    role         text not null check (role in ('admin', 'merchant')),
    secret_hash  text not null unique,
    last4        text not null,
    api_version  text not null,
    created_at   timestamptz not null default now(),
    revoked_at   timestamptz,
    check ((role = 'admin') = (merchant_id is null))
);

-- ---------------------------------------------------------------- ledger
create table accounts (
    id             bigserial primary key,
    owner_type     text not null check (owner_type in ('merchant', 'platform')),
    owner_id       text not null,
    kind           text not null,
    currency       text not null check (currency ~ '^[a-z]{3}$'),
    normal_side    text not null check (normal_side in ('debit', 'credit')),
    has_floor      boolean not null,
    -- Merchant accounts keep a running balance (sum of their postings), updated in the
    -- same transaction as the postings under a row lock. Platform accounts are "hot"
    -- (touched by every payment) and are never locked; their balance is computed.
    tracks_balance boolean not null,
    balance        bigint not null default 0,
    created_at     timestamptz not null default now(),
    unique (owner_type, owner_id, kind, currency),
    unique (id, currency)
);

create table journal_entries (
    id          bigserial primary key,
    kind        text not null,
    ref_type    text not null,
    ref_id      text not null,
    created_at  timestamptz not null default now()
);
create index journal_entries_ref on journal_entries (ref_type, ref_id);

create table postings (
    id          bigserial primary key,
    entry_id    bigint not null references journal_entries(id),
    account_id  bigint not null,
    currency    text not null,
    amount      bigint not null check (amount <> 0),
    created_at  timestamptz not null default now(),
    -- a posting's currency must be its account's currency
    foreign key (account_id, currency) references accounts (id, currency)
);
create index postings_account on postings (account_id, id);
create index postings_entry on postings (entry_id);

-- I3: every journal entry sums to zero per currency, checked at COMMIT time.
create function tally_check_entry_balanced() returns trigger language plpgsql as $$
begin
    if exists (select 1 from postings where entry_id = new.entry_id
               group by currency having sum(amount) <> 0) then
        raise exception 'journal entry % is unbalanced', new.entry_id
            using errcode = '23514';
    end if;
    return null;
end $$;

create constraint trigger postings_balanced
    after insert on postings
    deferrable initially deferred
    for each row execute function tally_check_entry_balanced();

-- The ledger is append-only: corrections are new reversing entries.
create function tally_forbid_change() returns trigger language plpgsql as $$
begin
    raise exception '% is append-only', tg_table_name using errcode = '42501';
end $$;

create trigger postings_append_only before update or delete on postings
    for each row execute function tally_forbid_change();
create trigger journal_entries_append_only before update or delete on journal_entries
    for each row execute function tally_forbid_change();

-- ---------------------------------------------------------------- payments
create table payment_intents (
    id               text primary key,
    merchant_id      text not null references merchants(id),
    amount           bigint not null check (amount > 0),
    currency         text not null,
    capture_method   text not null check (capture_method in ('automatic', 'manual')),
    status           text not null,
    amount_captured  bigint not null default 0,
    amount_refunded  bigint not null default 0,
    fee              bigint not null default 0,
    payment_method   text,
    last_error_code  text,
    metadata         jsonb not null default '{}',
    version          int not null default 0,
    processing_since timestamptz,
    created_at       timestamptz not null default now(),
    updated_at       timestamptz not null default now(),
    check (amount_captured <= amount),
    check (amount_refunded >= 0 and amount_refunded <= amount_captured)
);
create index payment_intents_merchant on payment_intents (merchant_id, created_at desc, id desc);
create index payment_intents_processing on payment_intents (processing_since) where status = 'processing';

-- One row per call we make to the processor. processor_key is the idempotency key we
-- send to the processor, so a retried call can never be applied twice over there.
create table processor_attempts (
    id                 text primary key,
    kind               text not null check (kind in ('charge', 'capture', 'refund')),
    payment_intent_id  text not null references payment_intents(id),
    refund_id          text,
    amount             bigint not null,
    processor_key      text not null unique,
    status             text not null check (status in ('pending', 'approved', 'declined')),
    decline_code       text,
    created_at         timestamptz not null default now(),
    finished_at        timestamptz
);
create index processor_attempts_pending on processor_attempts (created_at) where status = 'pending';

create table refunds (
    id                 text primary key,
    merchant_id        text not null references merchants(id),
    payment_intent_id  text not null references payment_intents(id),
    amount             bigint not null check (amount > 0),
    currency           text not null,
    status             text not null check (status in ('pending', 'succeeded', 'failed')),
    failure_reason     text,
    metadata           jsonb not null default '{}',
    version            int not null default 0,
    created_at         timestamptz not null default now(),
    updated_at         timestamptz not null default now()
);
create index refunds_merchant on refunds (merchant_id, created_at desc, id desc);

create table transfers (
    id                    text primary key,
    merchant_id           text not null references merchants(id),
    destination_merchant  text not null references merchants(id),
    amount                bigint not null check (amount > 0),
    currency              text not null,
    metadata              jsonb not null default '{}',
    created_at            timestamptz not null default now(),
    check (merchant_id <> destination_merchant)
);
create index transfers_merchant on transfers (merchant_id, created_at desc, id desc);

create table payouts (
    id           text primary key,
    merchant_id  text not null references merchants(id),
    amount       bigint not null check (amount > 0),
    currency     text not null,
    destination  text not null,
    status       text not null check (status in ('in_transit', 'paid', 'failed')),
    arrival_at   timestamptz not null,
    metadata     jsonb not null default '{}',
    version      int not null default 0,
    created_at   timestamptz not null default now(),
    updated_at   timestamptz not null default now()
);
create index payouts_merchant on payouts (merchant_id, created_at desc, id desc);
create index payouts_due on payouts (arrival_at) where status = 'in_transit';

-- Captured funds wait here until they become available to the merchant.
create table pending_funds (
    id            bigserial primary key,
    merchant_id   text not null references merchants(id),
    currency      text not null,
    amount        bigint not null check (amount > 0),
    source_id     text not null,
    available_on  timestamptz not null,
    released_at   timestamptz
);
create index pending_funds_due on pending_funds (available_on) where released_at is null;

-- ---------------------------------------------------------------- idempotency
create table idempotency_keys (
    id              bigserial primary key,
    api_key_id      text not null references api_keys(id),
    key             text not null,
    request_method  text not null,
    request_path    text not null,
    request_hash    text not null,
    recovery_point  text not null,
    context         jsonb not null default '{}',
    locked_at       timestamptz,
    lock_gen        bigint not null default 0,
    response_code   int,
    response_body   text,
    created_at      timestamptz not null default now(),
    last_run_at     timestamptz,
    unique (api_key_id, key)
);
create index idempotency_keys_created on idempotency_keys (created_at);

-- ---------------------------------------------------------------- events & webhooks
create table events (
    id           text primary key,
    seq          bigserial unique,
    merchant_id  text not null references merchants(id),
    type         text not null,
    payload      text not null,
    created_at   timestamptz not null default now()
);
create index events_merchant on events (merchant_id, created_at desc, id desc);

create table webhook_endpoints (
    id                   text primary key,
    merchant_id          text not null references merchants(id),
    url                  text not null,
    secret               text not null,
    previous_secret      text,
    previous_expires_at  timestamptz,
    enabled_events       text[] not null,
    status               text not null check (status in ('enabled', 'disabled')),
    failing_since        timestamptz,
    created_at           timestamptz not null default now()
);
create index webhook_endpoints_merchant on webhook_endpoints (merchant_id);

create table deliveries (
    id                bigserial primary key,
    event_id          text not null references events(id),
    endpoint_id       text not null references webhook_endpoints(id),
    status            text not null check (status in ('pending', 'delivered', 'dead')),
    attempts          int not null default 0,
    next_attempt_at   timestamptz not null default now(),
    last_status_code  int,
    last_error        text,
    created_at        timestamptz not null default now(),
    delivered_at      timestamptz
);
create index deliveries_due on deliveries (next_attempt_at) where status = 'pending';
create index deliveries_event on deliveries (event_id);
