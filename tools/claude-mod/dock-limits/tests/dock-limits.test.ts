import { expect, test } from 'claude-code/testing'
import { publish } from '../hooks/register'
import { buildDoc, joinPath, tempName } from '../hooks/writer'

const LIMITS = [
  { kind: 'five_hour', percentUsed: 34, resetsAt: '2026-12-02T18:00:00.000Z' },
  { kind: 'seven_day', percentUsed: 12.5, resetsAt: '2026-12-08T00:00:00.000Z' },
]

const MEASURE = {
  context: { window: 200000 },
  rateLimits: LIMITS,
  changed: ['rateLimits'],
} as never

const LOCK = 'claude-limits.lock'
const BASE = 'C:\\Temp\\dock-limits-r10' // a temp LOCALAPPDATA for the write path
const T_OLD = 1_764_000_000_000
const T_NEW = T_OLD + 1
const OLDER = [{ kind: 'five_hour', percentUsed: 10 }]
const NEWER = [{ kind: 'five_hour', percentUsed: 90 }]

const NEWER_DOC = {
  schema: 1,
  observedAt: new Date(T_NEW).toISOString(),
  windows: NEWER,
}

const okRun = () => ({
  value: { exitCode: 0, stdout: '', stderr: '', isStdoutTruncated: false, isStderrTruncated: false },
})

type On = (
  event: string,
  hook: (a: unknown, e: { path: string; text: string; argv: readonly string[] }) => unknown,
) => void

type Disk = ReturnType<typeof makeDisk>

/**
 * The Windows side of the write path against one flat folder on an in-memory
 * "disk": `cmd` takes the lock dir, renames the temp file and cleans up.
 * A `cmd /d /c` argv is run as one step: `&&` chains execute in order and an
 * `if exist <marker> ...` guard makes its step a no-op when the marker is gone
 * — exactly what the real shell does with one invocation.
 */
function makeDisk(): Disk {
  const files = new Map<string, string>()
  const temps: string[] = []
  const locks = new Set<string>()
  const markers = new Set<string>()
  let lockDirCalls = 0
  const base = (p: string) => p.split('\\').pop()!

  function write(path: string, text: string) {
    const name = base(path)
    if (name.endsWith('.tmp')) temps.push(name)
    files.set(name, text)
  }

  function read(path: string): string | undefined {
    return files.get(base(path))
  }

  function run(argv: readonly string[]): number {
    const segs: string[][] = [[]]
    for (const t of argv.slice(3)) {
      if (String(t) === '&&') segs.push([])
      else segs[segs.length - 1]!.push(String(t))
    }
    for (const seg of segs) {
      let i = 0
      if (seg[0] === 'if') {
        if (!markers.has(seg[2]!)) continue // guard failed: the guarded step is a no-op
        i = 3
      }
      const cmd = seg[i]
      const args = seg.slice(i + 1)
      if (cmd === 'mkdir') {
        const name = args[0]!
        if (name === LOCK) {
          lockDirCalls++
          if (locks.has(LOCK)) return 1
          locks.add(LOCK)
        } else if (name.startsWith(LOCK + '\\')) {
          markers.add(name) // owner marker of whoever just (re)created the lock
        } // else the folder create: 0 or 1, both fine
      } else if (cmd === 'rmdir') {
        if (!locks.has(LOCK)) return 1
        locks.delete(LOCK)
        markers.clear()
      } else if (cmd === 'move') {
        const [src, dst] = args.slice(-2)
        const text = files.get(src!)
        if (text === undefined) return 1
        files.delete(src!)
        files.set(dst!, text)
      } else if (cmd === 'del') {
        files.delete(args.slice(-1)[0]!)
      } else return 1
    }
    return 0
  }

  return { files, temps, locks, markers, lockCalls: () => lockDirCalls, write, read, run }
}

/** Wires the fake disk to the test harness; the tests drive the real hook end to end. */
function fakeOS(on: On, disk: Disk = makeDisk()) {
  on('fs.write', (_$, e) => {
    disk.write(e.path, e.text)
    return { value: undefined }
  })
  on('fs.read', (_$, e) => {
    const text = disk.read(e.path)
    return text === undefined ? { deny: 'ENOENT' } : { value: text }
  })
  on('process.run', (_$, e) => ({ value: { ...okRun().value, exitCode: disk.run(e.argv.map(String)) } }))
  return disk
}

type Gates = {
  write?: (path: string) => Promise<void>
  run?: (argv: readonly string[]) => Promise<void>
}

/**
 * An engine stand-in for direct `publish()` calls over the same fake disk,
 * with optional gates that pause a writer at one chosen step. Two stand-ins
 * sharing one disk are two processes on one machine.
 */
function miniEngine(disk: Disk, gates: Gates = {}) {
  return {
    env: { get: async (key: string) => (key === 'LOCALAPPDATA' ? BASE : undefined) },
    fs: {
      read: async (path: string) => {
        const text = disk.read(path)
        if (text === undefined) throw new Error('ENOENT')
        return text
      },
      write: async (path: string, text: string) => {
        await gates.write?.(path)
        disk.write(path, text)
      },
    },
    process: {
      run: async (argv: readonly string[]) => {
        await gates.run?.(argv)
        return { exitCode: disk.run(argv.map(String)) }
      },
    },
    clock: { sleep: async () => undefined },
  }
}

test('buildDoc: schema, observedAt and windows', () => {
  const text = buildDoc(LIMITS, 1_764_000_000_000)
  expect(JSON.parse(text as string)).toEqual({
    schema: 1,
    observedAt: new Date(1_764_000_000_000).toISOString(),
    windows: LIMITS,
  })
})

test('buildDoc: nothing to write when empty or invalid', () => {
  expect(buildDoc([], 1)).toBeUndefined()
  expect(buildDoc([{ kind: 'five_hour', percentUsed: Number.NaN }], 1)).toBeUndefined()
})

test('buildDoc: resetsAt is optional', () => {
  const doc = JSON.parse(buildDoc([{ kind: 'five_hour', percentUsed: 1 }], 1) as string)
  expect(doc.windows[0]).toEqual({ kind: 'five_hour', percentUsed: 1 })
})

test('buildDoc: a Fable window passes through unchanged, model fields included', () => {
  const fable = [
    { kind: 'seven_day_fable', percentUsed: 31, resetsAt: '2026-12-08T00:00:00.000Z' },
    { kind: 'seven_day_model', percentUsed: 22, model: 'claude-fable-1', modelName: 'Fable' },
  ]
  const doc = JSON.parse(buildDoc(fable, 1_764_000_000_000) as string)
  expect(doc.windows).toEqual(fable)
})

test('paths: same folder for temp and target', () => {
  expect(joinPath('C:\\Users\\x\\AppData\\Local\\', 'a')).toBe('C:\\Users\\x\\AppData\\Local\\a')
  // R10: the name carries pid + a random part, so two sessions in the same
  // millisecond cannot pick the same one.
  expect(tempName(5, 2, 99, 'ab12')).toBe('claude-limits.5.99.ab12.2.tmp')
  expect(tempName(5, 2, undefined, 'ab12')).toBe('claude-limits.5.np.ab12.2.tmp')
})

test('rateLimits change: temp write then rename, and next(e) answers', async ($, on) => {
  on('session.measure', (_$, e) => ({ changed: e.changed }))
  const writes: { path: string; text: string }[] = []
  const runs: { argv: readonly string[]; cwd?: string }[] = []
  let clockCalls = 0
  on('clock.now', () => ({ value: ++clockCalls === 1 ? T_OLD : T_OLD + 9999 }))
  on('env.get', () => ({ value: 'C:\\L' }))
  on('clock.sleep', () => ({ value: undefined }))
  on('fs.read', () => ({ deny: 'ENOENT' }))
  on('fs.write', (_$, e) => {
    writes.push({ path: e.path, text: e.text })
    return { value: undefined }
  })
  on('process.run', (_$, e) => {
    runs.push({ argv: e.argv, cwd: e.init?.cwd })
    return okRun()
  })

  const out = await $.session.measure(MEASURE)

  expect(out).toEqual({ changed: ['rateLimits'] })
  expect(writes.length).toBe(1)
  expect(writes[0]!.path.startsWith('C:\\L\\xperia-dock\\claude-limits.')).toBe(true)
  expect(writes[0]!.path.endsWith('.tmp')).toBe(true)
  const doc = JSON.parse(writes[0]!.text)
  expect(doc.windows).toEqual(LIMITS)
  // observedAt is the ARRIVAL time (the one and only clock read), not a later
  // write-run time.
  expect(doc.observedAt).toBe(new Date(T_OLD).toISOString())
  expect(clockCalls).toBe(1)
  const move = runs.find(r => r.argv.includes('move'))
  expect(move?.argv.slice(-2)[1]).toBe('claude-limits.json')
  expect(move?.cwd).toBe('C:\\L\\xperia-dock')
  expect(runs.some(r => r.argv.includes('mkdir') && r.argv.includes(LOCK))).toBe(true)
  expect(runs.some(r => r.argv.includes('rmdir') && r.argv.includes(LOCK))).toBe(true)
})

test('other changes write nothing', async ($, on) => {
  on('session.measure', (_$, e) => ({ changed: e.changed }))
  const writes: string[] = []
  on('fs.write', (_$, e) => {
    writes.push(e.path)
    return { value: undefined }
  })
  const out = await $.session.measure({ ...(MEASURE as object), changed: ['context'] } as never)
  expect(out).toEqual({ changed: ['context'] })
  expect(writes).toEqual([])
})

test('a failing write never throws into the host', async ($, on) => {
  on('session.measure', (_$, e) => ({ changed: e.changed }))
  on('clock.now', () => ({ value: T_OLD }))
  on('env.get', () => ({ value: 'C:\\L' }))
  on('clock.sleep', () => ({ value: undefined }))
  on('fs.read', () => ({ deny: 'ENOENT' }))
  on('fs.write', () => ({ deny: 'EACCES' }))
  on('process.run', () => okRun())
  const out = await $.session.measure(MEASURE)
  expect(out).toEqual({ changed: ['rateLimits'] })
})

test('R10a: reversed completion order never regresses to the older sample', async ($, on) => {
  on('session.measure', (_$, e) => ({ changed: e.changed }))
  on('env.get', () => ({ value: BASE }))
  on('clock.sleep', () => ({ value: undefined }))
  // The NEWER reading arrives first; the OLDER one completes LAST — the
  // regression order two concurrent sessions can produce. The third dispatch
  // repeats the observation now on disk (equal must skip).
  const clock = [T_NEW, T_OLD, T_NEW]
  let ci = 0
  on('clock.now', () => ({ value: clock[ci++]! }))
  const os = fakeOS(on as On)

  await $.session.measure({ ...(MEASURE as object), rateLimits: NEWER } as never) // observedAt T_NEW
  await $.session.measure({ ...(MEASURE as object), rateLimits: OLDER } as never) // observedAt T_OLD, last

  const doc = JSON.parse(os.files.get('claude-limits.json')!)
  expect(doc.observedAt).toBe(new Date(T_NEW).toISOString())
  expect(doc.windows).toEqual(NEWER)
  expect(os.temps.length).toBe(1) // the older sample was skipped, never wrote a temp
  expect([...os.files.keys()].filter(n => n.endsWith('.tmp'))).toEqual([]) // no leftovers
  expect(os.lockCalls()).toBe(2) // both samples ran under the cross-process lock

  // An EQUAL observation is skipped too: the sample on disk stays.
  await $.session.measure({ ...(MEASURE as object), rateLimits: LIMITS } as never) // observedAt T_NEW again
  expect(JSON.parse(os.files.get('claude-limits.json')!)).toEqual(doc)
  expect(os.temps.length).toBe(1)
})

test('R10b: same-millisecond writes keep distinct temp names, newest wins', async ($, on) => {
  on('session.measure', (_$, e) => ({ changed: e.changed }))
  on('env.get', () => ({ value: BASE }))
  on('clock.sleep', () => ({ value: undefined }))
  // Same ms and same counter (two processes): only the random part differs.
  expect(tempName(T_OLD, 0, undefined, 'aaa')).not.toBe(tempName(T_OLD, 0, undefined, 'bbb'))
  expect(tempName(T_OLD, 0, undefined, 'aaa')).not.toBe(tempName(T_OLD, 1, undefined, 'aaa'))
  expect(tempName(T_OLD, 0, 7, 'aaa')).not.toBe(tempName(T_OLD, 0, 8, 'aaa'))

  const clock = [T_OLD, T_NEW]
  let ci = 0
  on('clock.now', () => ({ value: clock[ci++]! }))
  const os = fakeOS(on as On)

  // Two readings published back to back in the same millisecond: both write,
  // the newer observation lands last.
  const [a, b] = await Promise.all([
    $.session.measure({ ...(MEASURE as object), rateLimits: OLDER } as never),
    $.session.measure({ ...(MEASURE as object), rateLimits: NEWER } as never),
  ])
  expect(a).toEqual({ changed: ['rateLimits'] })
  expect(b).toEqual({ changed: ['rateLimits'] })

  expect(os.temps.length).toBe(2) // both wrote, no clobber
  expect(new Set(os.temps).size).toBe(2) // distinct temp names
  const doc = JSON.parse(os.files.get('claude-limits.json')!)
  expect(doc.observedAt).toBe(new Date(T_NEW).toISOString()) // newest wins
  expect(doc.windows).toEqual(NEWER)
  expect([...os.files.keys()].filter(n => n.endsWith('.tmp'))).toEqual([])
})

test('R10c: corrupt or missing target is tolerated and replaced', async ($, on) => {
  on('session.measure', (_$, e) => ({ changed: e.changed }))
  on('env.get', () => ({ value: BASE }))
  on('clock.sleep', () => ({ value: undefined }))
  const clock = [T_NEW, T_OLD]
  let ci = 0
  on('clock.now', () => ({ value: clock[ci++]! }))
  const os = fakeOS(on as On)

  os.files.set('claude-limits.json', '{half a file') // corrupt: not a reason to lose the sample
  await $.session.measure({ ...(MEASURE as object), rateLimits: NEWER } as never)
  expect(JSON.parse(os.files.get('claude-limits.json')!)).toEqual({
    schema: 1,
    observedAt: new Date(T_NEW).toISOString(),
    windows: NEWER,
  })

  os.files.delete('claude-limits.json') // missing: same
  await $.session.measure({ ...(MEASURE as object), rateLimits: OLDER } as never)
  expect(JSON.parse(os.files.get('claude-limits.json')!).observedAt).toBe(new Date(T_OLD).toISOString())
})

test('R10d: paused after comparison, resumed after a newer publish: disk keeps the NEWER sample', async () => {
  const disk = makeDisk()
  let releaseOld!: () => void
  const oldGate = new Promise<void>(r => {
    releaseOld = r
  })
  let oldAtWrite!: () => void
  const oldPaused = new Promise<void>(r => {
    oldAtWrite = r
  })
  let releaseNew!: () => void
  const newGate = new Promise<void>(r => {
    releaseNew = r
  })
  let newAtRelease!: () => void
  const newReleasing = new Promise<void>(r => {
    newAtRelease = r
  })

  // The OLD writer pauses right AFTER its comparison (its next step is the
  // temp write) for longer than the takeover interval.
  const old$ = miniEngine(disk, {
    write: async p => {
      if (p.includes(`.${T_OLD}.`)) {
        oldAtWrite()
        await oldGate
      }
    },
  })
  // The NEW writer is held at its lock release: it has published and still
  // owns the lock when the delayed writer resumes — the finding's timeline.
  const new$ = miniEngine(disk, {
    run: async argv => {
      if (argv.includes('if') && argv.includes('rmdir')) {
        newAtRelease()
        await newGate
      }
    },
  })

  const pOld = publish(old$ as never, OLDER, T_OLD) // takes the lock, compares, pauses
  await oldPaused
  const pNew = publish(new$ as never, NEWER, T_NEW) // waits ~6 s, takes over the stale lock, publishes
  await newReleasing

  expect(JSON.parse(disk.files.get('claude-limits.json')!)).toEqual(NEWER_DOC)

  releaseOld()
  await pOld // the delayed writer resumes and finishes its steps

  // Disk keeps the NEWER sample: the delayed writer's rename was a no-op...
  expect(JSON.parse(disk.files.get('claude-limits.json')!)).toEqual(NEWER_DOC)
  expect([...disk.files.keys()].filter(n => n.endsWith('.tmp'))).toEqual([]) // its temp was cleaned up

  // ...and it did not remove the successor's lock or state.
  expect(disk.locks.has(LOCK)).toBe(true)
  expect(disk.markers.size).toBe(1)

  releaseNew()
  await pNew
  expect(disk.locks.has(LOCK)).toBe(false) // only the owner releases its own lock
})

test('R10e: resumed after the newer writer already released: still no overwrite', async () => {
  const disk = makeDisk()
  let releaseOld!: () => void
  const oldGate = new Promise<void>(r => {
    releaseOld = r
  })
  let oldAtWrite!: () => void
  const oldPaused = new Promise<void>(r => {
    oldAtWrite = r
  })
  const old$ = miniEngine(disk, {
    write: async p => {
      if (p.includes(`.${T_OLD}.`)) {
        oldAtWrite()
        await oldGate
      }
    },
  })

  const pOld = publish(old$ as never, OLDER, T_OLD) // paused after its comparison
  await oldPaused
  await publish(miniEngine(disk) as never, NEWER, T_NEW) // full publish, lock released
  releaseOld()
  await pOld // delayed writer resumes late

  expect(JSON.parse(disk.files.get('claude-limits.json')!)).toEqual(NEWER_DOC)
  expect([...disk.files.keys()].filter(n => n.endsWith('.tmp'))).toEqual([])
  expect(disk.locks.has(LOCK)).toBe(false) // nothing recreated, nothing clobbered
})
