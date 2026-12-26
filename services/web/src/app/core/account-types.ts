/**
 * Values mirror the `account_type` CHECK constraint in V2 exactly.
 *
 * <p>Lowercase on purpose: the same spelling crosses Postgres, Java, the Python service and this
 * client. Sending the Java constant name worked only by accident of Jackson's default binding.
 */
export const ACCOUNT_TYPES = [
  { value: 'checking', label: 'Checking' },
  { value: 'savings', label: 'Savings' },
  { value: 'credit_card', label: 'Credit card' },
  { value: 'brokerage', label: 'Brokerage' },
  { value: 'retirement', label: 'Retirement (401k, IRA)' },
  { value: 'property', label: 'Property (home, car)' },
  { value: 'loan', label: 'Loan or mortgage' },
  { value: 'cash', label: 'Cash' },
];

/** Whether a balance of this kind is money owed. The server's `AccountType.owed`. */
export function owedType(value: string): boolean {
  return value === 'credit_card' || value === 'loan';
}

export function accountTypeLabel(value: string): string {
  return ACCOUNT_TYPES.find((t) => t.value === value)?.label ?? value.replace('_', ' ');
}
