import type { SessionRateLimit } from 'claude-code'

/** Folder under %LOCALAPPDATA% and file name the XiNhan agent reads. */
export const FOLDER = 'xperia-dock'
export const FILE = 'claude-limits.json'

export type LimitsDoc = {
  schema: 1
  observedAt: string
  windows: { kind: string; percentUsed: number; resetsAt?: string; model?: string; modelName?: string }[]
}

/**
 * The file's content, or undefined when there is nothing worth writing.
 *
 * An empty reading (before the first response, or off a subscription) is not
 * written: it would wipe good values another session just stored.
 */
export function buildDoc(limits: readonly SessionRateLimit[], nowMs: number): string | undefined {
  const windows: LimitsDoc['windows'] = []
  for (const w of limits ?? []) {
    if (typeof w?.kind !== 'string' || typeof w.percentUsed !== 'number') continue
    if (!Number.isFinite(w.percentUsed)) continue
    const out: LimitsDoc['windows'][number] = { kind: w.kind, percentUsed: w.percentUsed }
    if (typeof w.resetsAt === 'string' && w.resetsAt !== '') out.resetsAt = w.resetsAt
    // Per-model windows (Fable) keep their model fields unchanged: the agent
    // maps only Fable and needs the name to tell it apart.
    const named = w as { model?: unknown; modelName?: unknown }
    if (typeof named.model === 'string' && named.model !== '') out.model = named.model
    if (typeof named.modelName === 'string' && named.modelName !== '') out.modelName = named.modelName
    windows.push(out)
  }
  if (windows.length === 0) return undefined
  const doc: LimitsDoc = { schema: 1, observedAt: new Date(nowMs).toISOString(), windows }
  return JSON.stringify(doc)
}

/** Joins with the Windows separator; the agent's default path is the same. */
export function joinPath(dir: string, name: string): string {
  return `${dir.replace(/[\\/]+$/, '')}\\${name}`
}

/**
 * Temp name that two concurrent sessions can never pick twice: the reading's
 * arrival time, the process id (`np` when the plugin environment exposes
 * none), a random part and the per-environment counter.
 */
export function tempName(nowMs: number, counter: number, pid: number | undefined, rand: string): string {
  return `claude-limits.${nowMs}.${pid ?? 'np'}.${rand}.${counter}.tmp`
}
