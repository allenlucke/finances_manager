import { FormGroup, FormGroupDirective } from '@angular/forms';

/**
 * Empties a form after a save that worked.
 *
 * A form stays "submitted" until its directive is reset, and Material paints a required field
 * red when it is empty in a submitted form. So `form.reset()` alone leaves the field the person
 * just filled in correctly looking like a failure. The directive is absent only when a test
 * calls the handler without a template.
 */
export function clearAfterSave<T extends FormGroup>(
  form: T,
  directive: FormGroupDirective | undefined,
  value: Parameters<T['reset']>[0],
): void {
  if (directive) {
    directive.resetForm(value);
  } else {
    form.reset(value);
  }
}
