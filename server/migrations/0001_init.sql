CREATE TABLE users (
  id TEXT PRIMARY KEY,
  basic INTEGER NOT NULL DEFAULT 0,
  premium INTEGER NOT NULL DEFAULT 0,
  created INTEGER NOT NULL
);
CREATE TABLE purchases (
  token TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  product TEXT NOT NULL,
  order_id TEXT,
  basic INTEGER NOT NULL,
  premium INTEGER NOT NULL,
  created INTEGER NOT NULL
);
CREATE TABLE jobs (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  engine TEXT NOT NULL,
  status_url TEXT NOT NULL,
  response_url TEXT NOT NULL,
  state TEXT NOT NULL,
  model_url TEXT,
  error TEXT,
  created INTEGER NOT NULL
);
CREATE INDEX jobs_user ON jobs(user_id);
CREATE TABLE signups (
  key TEXT PRIMARY KEY,
  n INTEGER NOT NULL
);
