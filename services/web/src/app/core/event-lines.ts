import { HttpEvent, HttpEventType } from '@angular/common/http';
import { Observable, concatMap, from, map } from 'rxjs';

/**
 * One JSON object a line, handed on as each line is completed.
 *
 * <p>Angular's progress event carries everything received so far, not what is new, so this keeps its
 * place. A line still being written waits for the rest of itself.
 */
export function eventLines<T>(source: Observable<HttpEvent<string>>): Observable<T> {
  return new Observable<T>((subscriber) => {
    let read = 0;
    const take = (all: string, finished: boolean): string[] => {
      const end = finished ? all.length : all.lastIndexOf('\n') + 1;
      const lines = all.slice(read, end).split('\n');
      read = Math.max(read, end);
      return lines.filter((line) => line.trim() !== '');
    };
    return source
      .pipe(
        map((event) => {
          if (event.type === HttpEventType.DownloadProgress) {
            return take((event as { partialText?: string }).partialText ?? '', false);
          }
          return event.type === HttpEventType.Response ? take(event.body ?? '', true) : [];
        }),
        concatMap((lines) => from(lines)),
        map((line) => JSON.parse(line) as T),
      )
      .subscribe(subscriber);
  });
}
