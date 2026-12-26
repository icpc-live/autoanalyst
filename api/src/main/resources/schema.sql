CREATE TABLE public.contest (
    id text PRIMARY KEY CHECK (btrim(id) <> ''),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
