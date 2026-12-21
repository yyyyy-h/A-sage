import { expect, test } from 'vitest';
import { readFeedback } from './PlanningReview';

const event = { id: 'a', title: '数据库作业', allDay: false, startsAt: '', endsAt: '', description: '', taskId: null };
const events = [event, {...event, id: 'b', title: '英语听力'}];
test('feedback is previewed by unique title and only explicit durations count', () => {
  const changes = readFeedback('数据库作业做完了用了45分钟，英语听力推迟', events);
  expect(changes.a).toMatchObject({ outcome: 'done', actualMinutes: 45 });
  expect(changes.b).toMatchObject({ outcome: 'postponed', actualMinutes: null });
  expect(readFeedback('数据库作业没做完', events).a.outcome).toBe('missed');
});
test('ambiguous names and questions do not prefill feedback', () => {
  expect(readFeedback('数据库作业做完了', [...events, {...event, id: 'c'}])).toEqual({});
  expect(readFeedback('数据库作业推迟吗？', events)).toEqual({});
});
