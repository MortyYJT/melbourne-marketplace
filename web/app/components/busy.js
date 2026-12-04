// While one action of a group (the buttons of a card or panel) is running, every button of the group is disabled,
// so a second action cannot start on top of the first. Returns a function that re-enables them.
export function lockActions(button) {
  const group = [...(button.closest('.actions, .stack')?.querySelectorAll('button') ?? [button])];
  const before = group.map(node => node.disabled);
  for (const node of group) node.disabled = true;
  button.setAttribute('aria-busy', 'true');
  return () => { group.forEach((node, i) => { if (node.isConnected) node.disabled = before[i]; }); button.removeAttribute('aria-busy'); };
}
