/** A checkbox represents a config key; a selected reference may pin its version. */
export const referenceKey = (ref: string) => ref.split("@", 1)[0];

export function selectReference(
  refs: string[],
  key: string,
  checked: boolean,
): string[] {
  const matches = (ref: string) => referenceKey(ref) === referenceKey(key);
  if (!checked) return refs.filter((ref) => !matches(ref));
  return refs.some(matches) ? [...refs] : [...refs, key];
}
