import { Database } from 'bun:sqlite'
import { mkdirSync } from 'node:fs'
import type { SubscriptionRow } from '../../common/shelf.ts'

const dataDir = '/data'
mkdirSync(dataDir, { recursive: true })

export const db = new Database(`${dataDir}/shelf.db`)
db.exec(`
  PRAGMA busy_timeout=5000;
  PRAGMA journal_mode=WAL;
  PRAGMA foreign_keys=ON;
  CREATE TABLE IF NOT EXISTS library(id INTEGER PRIMARY KEY CHECK(id=1), namespace TEXT NOT NULL);
  INSERT OR IGNORE INTO library VALUES(1, hex(randomblob(16)));
  CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
  CREATE TABLE IF NOT EXISTS subscriptions(
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    site TEXT NOT NULL,
    vod INTEGER NOT NULL,
    title TEXT NOT NULL,
    year TEXT NOT NULL,
    folder TEXT NOT NULL,
    name TEXT NOT NULL,
    poster TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'active',
    last_new INTEGER NOT NULL,
    checked INTEGER NOT NULL,
    due INTEGER NOT NULL,
    last_error TEXT NOT NULL DEFAULT '',
    UNIQUE(site, vod)
  );
  CREATE TABLE IF NOT EXISTS episodes(
    subscription INTEGER NOT NULL REFERENCES subscriptions(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    position INTEGER NOT NULL,
    status TEXT NOT NULL,
    retry_at INTEGER NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT NOT NULL DEFAULT '',
    PRIMARY KEY(subscription, name)
  );
  CREATE INDEX IF NOT EXISTS episode_order ON episodes(subscription, position);
  CREATE INDEX IF NOT EXISTS active_subscriptions ON subscriptions(due, id) WHERE status='active';
  CREATE INDEX IF NOT EXISTS pending_counts ON episodes(subscription, attempts) WHERE status='pending';
  CREATE INDEX IF NOT EXISTS pending_episodes ON episodes(retry_at, subscription, position) WHERE status='pending';
`)

export const { namespace } = db.query<{ namespace: string }, []>('SELECT namespace FROM library').get()!
const subscriptionFields = `id, site, vod, title, year, folder, name, poster, status,
  last_new AS lastNew, checked, due, last_error AS lastError,
  (SELECT name FROM episodes WHERE subscription=subscriptions.id ORDER BY position DESC LIMIT 1) AS latestEpisode`
export const listSubscriptions = db.query<SubscriptionRow, []>(
  `SELECT ${subscriptionFields} FROM subscriptions ORDER BY status = 'ended', last_new DESC, id DESC`,
)
export const getSubscription = db.query<SubscriptionRow, [number]>(
  `SELECT ${subscriptionFields} FROM subscriptions WHERE id=?`,
)
