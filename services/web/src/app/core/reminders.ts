import { Reminder } from './models';
import { shortDate, today } from './money';

/** Due today or overdue, and not put off past today. */
export function isDue(reminder: Reminder, now = today()): boolean {
  return reminder.active && reminder.dueOn <= now && !isPutOff(reminder, now);
}

/** Somebody asked not to hear of it until a day that has not come. */
export function isPutOff(reminder: Reminder, now = today()): boolean {
  return !!reminder.snoozedUntil && reminder.snoozedUntil > now;
}

/** "overdue by 3 days", "due today", "due in 12 days". Computed from the date, never guessed. */
export function whenDue(reminder: Reminder, now = today()): string {
  const days = Math.round((Date.parse(reminder.dueOn) - Date.parse(now)) / 86_400_000);
  if (days < 0) return `overdue by ${-days} day${days === -1 ? '' : 's'}`;
  if (days === 0) return 'due today';
  if (days === 1) return 'due tomorrow';
  return `due in ${days} days`;
}

/** What pressing Done did, in the same words wherever it was pressed. */
export function doneWords(after: Reminder): string {
  return after.active
    ? `Done. Next: ${shortDate(after.dueOn)}.`
    : `Done. "${after.title}" is finished.`;
}
