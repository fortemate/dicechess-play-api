-- The public listing of recently finished games (`GET /games/finished`).
--
-- Additive and re-runnable, like V5: `IF NOT EXISTS` on the column and the index, and a backfill that
-- only touches rows it has not answered yet, so a second run changes nothing.

-- ── 1. How many turns the game had ────────────────────────────────────────────────────────────
-- One per turn of a side (a roll and the moves made with it). Until now that number lived only in
-- the archive payload, and decoding a payload per listed row is too costly for a public route.
-- Nullable: a row whose archive is missing or malformed keeps NULL, which the route serves as "unknown".
ALTER TABLE game_results
    ADD COLUMN IF NOT EXISTS turns integer;

-- The one-off exception to "rows are written once": existing rows take the length of their archived
-- `turns`. From here on the terminal save writes the column with the rest of the row.
UPDATE game_results r
SET turns = jsonb_array_length(a.payload -> 'turns')
FROM game_archive a
WHERE a.game_id = r.game_id
  AND r.turns IS NULL
  AND jsonb_typeof(a.payload -> 'turns') = 'array';

-- ── 2. The window read ────────────────────────────────────────────────────────────────────────
-- The listing reads the rows of a recent window that have a sporting outcome — never an aborted game,
-- which has none — newest first, with the game id as the tie-break that makes the order total. The
-- predicate is spelled exactly as the query spells it, so the planner can match the two, and it holds
-- everything the default request filters on: its count never visits the table.
CREATE INDEX IF NOT EXISTS game_results_finished_listing_idx
    ON game_results (finished_at DESC, game_id DESC)
    WHERE termination <> 'aborted' AND result IS NOT NULL;
