import {
  NEVER_EDITED,
  sessionSlotKey,
  type AssessmentItem,
  type AttendanceSession,
  type CourseTracker,
  type CourseTrackerData,
} from './tracker-types';
import { deduplicateSessions } from './attendance-calc';

/**
 * Merging two copies of the tracker data, by the same rules as the app's
 * TrackerMerge.kt: each part carries its own time (marks, points items,
 * deletions, the course's rules), so devices that changed different things in
 * one course keep both. Change the two together.
 */

function ms(iso: string | null | undefined): number | null {
  const t = iso ? Date.parse(iso) : NaN;
  return Number.isFinite(t) ? t : null;
}

const updatedAtMs = (tracker: CourseTracker) => ms(tracker.updatedAt) ?? 0;
const markedAtMs = (session: AttendanceSession) => ms(session.markedAt) ?? 0;
const isWork = (s: AttendanceSession) => !!s.isCustom || s.status !== 'unmarked';

/** An empty map is left out, as the app does, so two copies compare equal. */
function orNone(map: Record<string, string>): Record<string, string> | undefined {
  return Object.keys(map).length > 0 ? map : undefined;
}

/** Both maps' times, the later one per key. */
function latestTimes(a: Record<string, string> = {}, b: Record<string, string> = {}): Record<string, string> {
  const out = { ...a };
  for (const [key, at] of Object.entries(b)) if ((ms(at) ?? 0) > (ms(out[key]) ?? -1)) out[key] = at;
  return out;
}

/**
 * Local vs cloud, tracker by tracker. Trackers on one side only are kept. A
 * stale cloud snapshot must never revert a just-applied local update whose
 * upload is still in flight (check-in, event, refetch before the upsert lands).
 */
export function mergeTrackerData(local: CourseTrackerData, cloud: CourseTrackerData): CourseTrackerData {
  const trackers: Record<string, CourseTracker> = { ...cloud.trackers };
  for (const [key, mine] of Object.entries(local.trackers)) {
    const theirs = trackers[key];
    if (!theirs) trackers[key] = mine;
    else trackers[key] = updatedAtMs(mine) >= updatedAtMs(theirs) ? mergeTracker(mine, theirs) : mergeTracker(theirs, mine);
  }
  return { version: 1, trackers };
}

/** `newer` with everything the student changed later, or only, in `older`. */
function mergeTracker(newer: CourseTracker, older: CourseTracker): CourseTracker {
  const rules = laterRules(newer, older);
  return {
    ...newer,
    settingsConfirmed: rules.settingsConfirmed,
    rulesUpdatedAt: rules.rulesUpdatedAt,
    attendance: {
      ...mergeAttendance(newer, older),
      maxAbsencesAllowed: rules.attendance.maxAbsencesAllowed,
      minAttendancePercent: rules.attendance.minAttendancePercent,
    },
    points: {
      ...mergeItems(newer, older),
      useWeightedCategories: rules.points.useWeightedCategories,
      gradingScale: rules.points.gradingScale,
      totalPoints: rules.points.totalPoints,
    },
  };
}

/** Whose limits and scale count: confirmed ones over seeded defaults, else the ones changed last. */
function laterRules(newer: CourseTracker, older: CourseTracker): CourseTracker {
  if (newer.settingsConfirmed !== older.settingsConfirmed) return newer.settingsConfirmed ? newer : older;
  const at = (t: CourseTracker) => ms(t.rulesUpdatedAt) ?? updatedAtMs(t);
  return at(older) > at(newer) ? older : newer;
}

/** Every item of both copies, the later version of each, without those deleted since. */
function mergeItems(newer: CourseTracker, older: CourseTracker): CourseTracker['points'] {
  const removed = latestTimes(newer.points.removedAssessments, older.points.removedAssessments);
  const olderById = new Map(older.points.assessments.map((a) => [a.id, a]));
  const newerIds = new Set(newer.points.assessments.map((a) => a.id));
  const latest = [
    ...newer.points.assessments.map((item) => {
      const other = olderById.get(item.id);
      const otherIsLater =
        other && (ms(other.updatedAt) ?? updatedAtMs(older)) > (ms(item.updatedAt) ?? updatedAtMs(newer));
      return otherIsLater ? other : item;
    }),
    ...older.points.assessments.filter((a) => !newerIds.has(a.id)),
  ];
  // An item without a time next to a tombstone is a stale copy from a version without tombstones.
  const kept = latest.filter((a) => !(a.id in removed) || (ms(a.updatedAt) ?? -1) > (ms(removed[a.id]) ?? 0));
  for (const item of kept) delete removed[item.id];
  return { ...newer.points, assessments: kept, removedAssessments: orNone(removed) };
}

/**
 * The sessions of `newer` with the student's own work from `older` added back,
 * without the slots whose latest change was a deletion. A mark made after the
 * deletion keeps its slot.
 */
function mergeAttendance(newer: CourseTracker, older: CourseTracker): CourseTracker['attendance'] {
  const a = newer.attendance;
  const b = older.attendance;
  const sessions = mergeMarks(a.sessions, b.sessions);
  const workAt = new Map<string, number>();
  for (const s of sessions) {
    if (isWork(s)) workAt.set(sessionSlotKey(s), Math.max(workAt.get(sessionSlotKey(s)) ?? 0, markedAtMs(s)));
  }
  const removed = [...new Set([...a.removedSessionKeys, ...b.removedSessionKeys])].filter((slot) => {
    const inA = slotChangedMs(newer, slot);
    const inB = slotChangedMs(older, slot);
    const removedLast = (inB > inA ? b : a).removedSessionKeys.includes(slot);
    return removedLast && (workAt.get(slot) ?? -1) <= Math.max(inA, inB);
  });
  const gone = new Set(removed);
  return {
    ...a,
    sessions: gone.size > 0 ? sessions.filter((s) => !gone.has(sessionSlotKey(s))) : sessions,
    removedSessionKeys: removed,
    slotChangedAt: orNone(latestTimes(a.slotChangedAt, b.slotChangedAt)),
  };
}

/** When a slot was last deleted or brought back in `tracker`; -1 when it never was. */
function slotChangedMs(tracker: CourseTracker, slot: string): number {
  return (
    ms(tracker.attendance.slotChangedAt?.[slot]) ??
    (tracker.attendance.removedSessionKeys.includes(slot) ? updatedAtMs(tracker) : -1)
  );
}

/**
 * A session both lists have takes the status changed last (the newer copy on a
 * tie or without clocks), and a marked or custom session only `older` has is
 * kept. Unmarked generated sessions are not carried over; the reconciler
 * regenerates them.
 */
function mergeMarks(newer: AttendanceSession[], older: AttendanceSession[]): AttendanceSession[] {
  const olderById = new Map(older.map((s) => [s.id, s]));
  const olderBySlot = new Map(older.map((s) => [sessionSlotKey(s), s]));
  let changed = false;
  const merged = newer.map((s) => {
    const other = olderById.get(s.id) ?? olderBySlot.get(sessionSlotKey(s));
    if (!other || markedAtMs(other) <= markedAtMs(s)) return s;
    changed = true;
    return { ...other, id: s.id };
  });
  const have = new Set(merged.flatMap((s) => [s.id, sessionSlotKey(s)]));
  const extra = older.filter((s) => isWork(s) && !have.has(s.id) && !have.has(sessionSlotKey(s)));
  return changed || extra.length > 0 ? deduplicateSessions([...merged, ...extra]) : newer;
}

/** The parts of a course's rules that merge as one. */
function rulesOf(t: CourseTracker): string {
  return JSON.stringify([
    t.settingsConfirmed,
    t.attendance.maxAbsencesAllowed,
    t.attendance.minAttendancePercent,
    t.points.useWeightedCategories,
    t.points.gradingScale,
    t.points.totalPoints,
  ]);
}

function sameItem(a: AssessmentItem, b: AssessmentItem): boolean {
  return JSON.stringify({ ...a, updatedAt: null }) === JSON.stringify({ ...b, updatedAt: null });
}

/**
 * `next` with a time on every part that differs from `prev`: its new
 * `updatedAt`. Parts that did not change keep their time, or get the tracker's
 * previous one when they have none yet; otherwise they would look as new as
 * the edit and undo another device's change.
 */
export function stampTracker(prev: CourseTracker | undefined, next: CourseTracker): CourseTracker {
  const now = next.updatedAt;
  const since = prev?.updatedAt ?? NEVER_EDITED;
  const rulesChanged = prev ? rulesOf(prev) !== rulesOf(next) : next.settingsConfirmed;

  const prevSessions = new Map((prev?.attendance.sessions ?? []).map((s) => [s.id, s]));
  const sessions = next.attendance.sessions.map((s) => {
    const before = prevSessions.get(s.id);
    if (before ? before.status === s.status : s.status === 'unmarked' || s.markedAt) return s;
    return { ...s, markedAt: now };
  });

  const hadRemoved = new Set(prev?.attendance.removedSessionKeys ?? []);
  const hasRemoved = new Set(next.attendance.removedSessionKeys ?? []);
  const slots: Record<string, string> = {};
  for (const slot of hadRemoved) slots[slot] = since;
  Object.assign(slots, prev?.attendance.slotChangedAt);
  for (const slot of new Set([...hadRemoved, ...hasRemoved])) {
    if (hadRemoved.has(slot) !== hasRemoved.has(slot)) slots[slot] = now;
  }

  const prevItems = new Map((prev?.points.assessments ?? []).map((a) => [a.id, a]));
  const assessments = next.points.assessments.map((a) => {
    const before = prevItems.get(a.id);
    return { ...a, updatedAt: before && sameItem(before, a) ? (before.updatedAt ?? since) : now };
  });
  const removedItems: Record<string, string> = { ...prev?.points.removedAssessments };
  for (const id of prevItems.keys()) removedItems[id] = now;
  for (const a of assessments) delete removedItems[a.id];

  return {
    ...next,
    rulesUpdatedAt: rulesChanged ? now : (prev?.rulesUpdatedAt ?? since),
    attendance: { ...next.attendance, sessions, slotChangedAt: orNone(slots) },
    points: { ...next.points, assessments, removedAssessments: orNone(removedItems) },
  };
}

/** An edit's result with every changed tracker stamped (see stampTracker). */
export function stampEdits(prev: CourseTrackerData, next: CourseTrackerData): CourseTrackerData {
  // By id: an edit may also move a tracker from a legacy key to its canonical one.
  const before = new Map(Object.values(prev.trackers).map((t) => [t.id, t]));
  const trackers: Record<string, CourseTracker> = {};
  for (const [key, tracker] of Object.entries(next.trackers)) {
    const old = before.get(tracker.id);
    trackers[key] = old === tracker ? tracker : stampTracker(old, tracker);
  }
  return { ...next, trackers };
}
