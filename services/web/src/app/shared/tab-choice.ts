/** A choice kept for this browser tab, or the one it starts on. */
export function rememberedChoice<T extends string>(
  key: string,
  choices: { value: T }[],
  start: T,
): T {
  try {
    const kept = sessionStorage.getItem(key);
    return choices.find((choice) => choice.value === kept)?.value ?? start;
  } catch {
    return start;
  }
}

export function rememberChoice(key: string, value: string): void {
  try {
    sessionStorage.setItem(key, value);
  } catch {
    // Only a convenience: the choice still holds while the screen is open.
  }
}
