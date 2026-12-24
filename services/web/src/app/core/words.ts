/** "1 transaction", "2 transactions". A person never reads "transaction(s)". */
export function counted(n: number, singular: string, plural = `${singular}s`): string {
  return `${n} ${n === 1 ? singular : plural}`;
}
