import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/pocketbase', () => ({ pb: { collection: vi.fn(), filter: vi.fn() } }));

import { applySetAttendanceStatus, applyUpsertTracker } from './course-tracker-store';
import { mergeTrackerData, stampEdits } from './tracker-merge';
import {
  NEVER_EDITED,
  createDefaultTracker,
  parseTrackerData,
  serializeTrackerData,
  sessionSlotKey,
  type AssessmentItem,
  type CourseTracker,
  type CourseTrackerData,
} from './tracker-types';

const KEY = 'mat101';
const IDENTITY = { courseName: 'Algebra', courseCode: 'MAT101' };
const at = (hour: number) => `2026-10-01T${String(hour).padStart(2, '0')}:00:00.000Z`;

const item = (id: string, earnedPoints = 10): AssessmentItem => ({ id, name: id, earnedPoints, maxPoints: 20 });
const session = (date: string) => ({
  id: `s-${date}`,
  date,
  startTime: '08:00',
  title: 'Algebra',
  sessionType: 'lecture' as const,
  status: 'unmarked' as const,
});

function base(): CourseTrackerData {
  const tracker = createDefaultTracker(IDENTITY);
  tracker.updatedAt = at(1);
  tracker.attendance.sessions = [session('2026-09-07'), session('2026-09-14')];
  tracker.points.assessments = [item('midterm')];
  return { version: 1, trackers: { [KEY]: tracker } };
}

/** An edit at `hour`, stamped the way the hook does it. */
function edit(data: CourseTrackerData, hour: number, change: (t: CourseTracker) => CourseTracker): CourseTrackerData {
  const next = { ...change(structuredClone(data.trackers[KEY])), updatedAt: at(hour) };
  return stampEdits(data, { version: 1, trackers: { [KEY]: next } });
}
const mark = (index: number, status: 'present' | 'absent') => (t: CourseTracker) => {
  t.attendance.sessions[index].status = status;
  return t;
};
const withItems = (change: (items: AssessmentItem[]) => AssessmentItem[]) => (t: CourseTracker) => ({
  ...t,
  points: { ...t.points, assessments: change(t.points.assessments) },
});
/** Merged from either side: which copy is "local" must not matter. */
function merged(a: CourseTrackerData, b: CourseTrackerData): CourseTracker {
  const one = mergeTrackerData(a, b).trackers[KEY];
  expect(mergeTrackerData(b, a).trackers[KEY]).toEqual(one);
  return one;
}

describe('mergeTrackerData part by part', () => {
  it('keeps scores added on one device when another marks attendance later', () => {
    const phone = edit(base(), 2, withItems((items) => [...items, item('final')]));
    const web = edit(base(), 3, mark(0, 'present'));
    const result = merged(phone, web);
    expect(result.points.assessments.map((a) => a.id).sort()).toEqual(['final', 'midterm']);
    expect(result.attendance.sessions[0].status).toBe('present');
  });

  it('takes the later mark of a session, not the later tracker', () => {
    const phone = edit(edit(base(), 2, mark(0, 'absent')), 5, mark(1, 'present'));
    const web = edit(base(), 3, mark(0, 'present'));
    expect(merged(phone, web).attendance.sessions.map((s) => s.status)).toEqual(['present', 'present']);
  });

  it('does not bring a deleted item back, but keeps one changed after the deletion', () => {
    const removed = edit(base(), 3, withItems(() => []));
    expect(merged(removed, edit(base(), 4, mark(0, 'present'))).points.assessments).toEqual([]);
    const changedLater = edit(base(), 5, withItems(() => [item('midterm', 15)]));
    expect(merged(removed, changedLater).points.assessments[0].earnedPoints).toBe(15);
  });

  it('follows the later of deleting a session and bringing it back', () => {
    const slot = sessionSlotKey(session('2026-09-07'));
    const removed = edit(base(), 3, (t) => ({
      ...t,
      attendance: { ...t.attendance, sessions: t.attendance.sessions.slice(1), removedSessionKeys: [slot] },
    }));
    expect(merged(removed, edit(base(), 4, mark(1, 'present'))).attendance.removedSessionKeys).toEqual([slot]);
    const back = edit(removed, 6, (t) => ({
      ...t,
      attendance: { ...t.attendance, sessions: [session('2026-09-07'), ...t.attendance.sessions], removedSessionKeys: [] },
    }));
    expect(merged(removed, back).attendance.sessions).toHaveLength(2);
  });

  it('merges the rules by their own time and prefers confirmed ones', () => {
    const limits = edit(base(), 2, (t) => ({
      ...t,
      settingsConfirmed: true,
      attendance: { ...t.attendance, maxAbsencesAllowed: 7 },
    }));
    const result = merged(limits, edit(base(), 4, mark(0, 'present')));
    expect(result.settingsConfirmed).toBe(true);
    expect(result.attendance.maxAbsencesAllowed).toBe(7);
  });

  it('never lets a blank course replace the real one', () => {
    const blank = createDefaultTracker(IDENTITY);
    expect(blank.updatedAt).toBe(NEVER_EDITED);
    const populated = applyUpsertTracker(
      { version: 1, trackers: {} },
      { ...blank, attendance: { ...blank.attendance, sessions: [session('2026-09-07')] } },
      { edited: false }
    );
    const real = edit(base(), 2, mark(0, 'absent'));
    const result = merged(stampEdits({ version: 1, trackers: {} }, populated), real);
    expect(result.points.assessments).toHaveLength(1);
    expect(result.attendance.sessions[0].status).toBe('absent');
  });
});

describe('what the app wrote survives the web', () => {
  it('keeps every time the app stores through a parse and an edit', () => {
    const app = base();
    const tracker = app.trackers[KEY];
    tracker.rulesUpdatedAt = at(1);
    tracker.attendance.sessions[0] = { ...tracker.attendance.sessions[0], status: 'absent', markedAt: at(2) };
    tracker.attendance.slotChangedAt = { '2026-09-21_08:00_lecture': at(2) };
    tracker.points.assessments[0].updatedAt = at(1);
    tracker.points.removedAssessments = { quiz: at(2) };
    const read = parseTrackerData(serializeTrackerData(app))!;
    expect(read).toEqual(app);

    // A web mark is newer than the app's, so the phone no longer undoes it.
    const web = stampEdits(read, applySetAttendanceStatus(read, IDENTITY, 's-2026-09-07', 'present'));
    const after = web.trackers[KEY];
    expect(after.points.removedAssessments).toEqual({ quiz: at(2) });
    expect(after.attendance.slotChangedAt).toEqual({ '2026-09-21_08:00_lecture': at(2) });
    expect(after.points.assessments[0].updatedAt).toBe(at(1));
    expect(merged(web, app).attendance.sessions[0].status).toBe('present');
  });
});
