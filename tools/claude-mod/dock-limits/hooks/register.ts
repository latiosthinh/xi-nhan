import type { EngineInterface, Register } from 'claude-code'
import { buildDoc, FILE, FOLDER, joinPath, tempName } from './writer'

// Per-environment; fine to lose on reload.
let counter = 0
let chain: Promise<void> = Promise.resolve()

const LOCK = 'claude-limits.lock'
const RETRY_MS = 200
const RETRIES = 30 // ~6 s of waiting, then one stale-lock takeover

/** Mods get no `process`; fall back to `np` and rely on random + counter. */
function pid(): number | undefined {
  const g = globalThis as { process?: { pid?: number } }
  return typeof g.process?.pid === 'number' ? g.process.pid : undefined
}

/** Runs a cmd step; returns its exit code and never throws (-1 on failure). */
async function run($: EngineInterface, argv: readonly string[], cwd: string): Promise<number> {
  try {
    return (await $.process.run(argv, { cwd })).exitCode
  } catch {
    return -1
  }
}

/**
 * Takes the cross-process lock: an atomic `mkdir` of a lock directory next to
 * the target, chained (same cmd step) with this writer's own owner marker
 * inside it. The marker carries the writer id (pid + random + counter); every
 * step after the comparison runs only while the marker is still there, so a
 * writer paused long enough to lose its lock to a takeover can neither publish
 * nor release the successor's lock. Retries briefly; a lock left behind is
 * taken over once after the stale timeout, replacing the directory (and any
 * old marker) in one cmd step.
 */
async function acquire($: EngineInterface, dir: string, marker: string): Promise<boolean> {
  for (let i = 0; ; i++) {
    if ((await run($, ['cmd', '/d', '/c', 'mkdir', LOCK, '&&', 'mkdir', marker], dir)) === 0) return true
    if (i >= RETRIES) {
      return (
        (await run($, ['cmd', '/d', '/c', 'rmdir', '/S', '/Q', LOCK, '&&', 'mkdir', LOCK, '&&', 'mkdir', marker], dir)) === 0
      )
    }
    try {
      await $.clock.sleep(RETRY_MS)
    } catch {
      return false
    }
  }
}

/** The observedAt on disk, or undefined when the file is missing or corrupt. */
async function readObservedAt($: EngineInterface, dir: string): Promise<number | undefined> {
  try {
    const doc = JSON.parse(await $.fs.read(joinPath(dir, FILE))) as { observedAt?: unknown }
    const ms = typeof doc.observedAt === 'string' ? Date.parse(doc.observedAt) : NaN
    return Number.isFinite(ms) ? ms : undefined
  } catch {
    return undefined
  }
}

/**
 * The write path. `observedAtMs` is when the reading ARRIVED, which is what
 * the doc must show and what the compare below ranks by: a sample whose
 * observation is already on disk (newer or equal) is never overwritten, so
 * two sessions cannot regress the file to older data. Under the lock the
 * rename stays temp-file + `move /Y`, so the agent never reads half a file.
 *
 * Every step after the comparison is guarded by the writer's owner marker and
 * runs in one cmd step: the rename only while the marker is still in the lock
 * directory, the release only for the writer's OWN lock. A writer that was
 * paused after its comparison either was never deposed (then its comparison is
 * still valid — nobody else could write) or lost its lock to a takeover (its
 * marker went with the old directory), so it can neither overwrite the
 * successor's newer sample nor remove the successor's lock.
 * Called from the queue in register and directly by the tests.
 */
export async function publish(
  $: EngineInterface,
  limits: Parameters<typeof buildDoc>[0],
  observedAtMs: number,
): Promise<void> {
  const text = buildDoc(limits, observedAtMs)
  if (text === undefined) return
  const base = await $.env.get('LOCALAPPDATA')
  if (!base) return
  const dir = joinPath(base, FOLDER)
  await run($, ['cmd', '/d', '/c', 'mkdir', FOLDER], base) // 1 = the folder is already there
  const marker = joinPath(LOCK, `owned.${pid() ?? 'np'}.${Math.random().toString(36).slice(2, 10)}.${counter++}`)
  if (!(await acquire($, dir, marker))) return
  try {
    const seen = await readObservedAt($, dir)
    if (seen !== undefined && seen >= observedAtMs) return
    const tmp = tempName(observedAtMs, counter++, pid(), Math.random().toString(36).slice(2, 10))
    await $.fs.write(joinPath(dir, tmp), text)
    await run($, ['cmd', '/d', '/c', 'if', 'exist', marker, 'move', '/Y', tmp, FILE], dir)
    await run($, ['cmd', '/d', '/c', 'del', '/Q', tmp], dir) // no-op when the rename happened
  } finally {
    await run($, ['cmd', '/d', '/c', 'if', 'exist', marker, 'rmdir', '/S', '/Q', LOCK], dir)
  }
}

export const register: Register = on => {
  on('session.measure', async ($, e, next) => {
    if (e.changed.includes('rateLimits')) {
      // observedAt is when the reading ARRIVED, not when this queued write
      // eventually runs; the compare in publish() ranks by it.
      let observedAt: number
      try {
        observedAt = await $.clock.now()
      } catch {
        observedAt = Date.now()
      }
      const limits = e.rateLimits
      // One write at a time per environment (arrival order); the lock in
      // publish() covers the other sessions and processes.
      chain = chain
        .then(() => publish($, limits, observedAt))
        .catch(() => {
          // Never throws into the host; the next reading tries again.
        })
      await chain
    }
    return next(e)
  })
}
