// A small yes/no dialog for actions that are hard to undo. Resolves true only when the visitor confirms.
import {h} from '../dom.js';
import {t} from '../i18n/index.js';

export function confirmDialog({title, text, yes, no = t('confirm.cancelNo')}) {
  return new Promise(resolve => {
    let answer = false;
    const dialog = h('dialog', {class: 'dialog', 'aria-labelledby': 'confirm-title', 'aria-describedby': 'confirm-text'},
      h('div', {class: 'dialog__head'}, h('h2', {id: 'confirm-title'}, title)),
      h('p', {id: 'confirm-text'}, text),
      h('div', {class: 'dialog__actions'},
        h('button', {class: 'btn', type: 'button', onclick: () => dialog.close()}, no),
        h('button', {class: 'btn btn--primary', type: 'button', onclick: () => { answer = true; dialog.close(); }}, yes)));
    dialog.addEventListener('close', () => { removeAfterClose(dialog); resolve(answer); });
    document.body.append(dialog);
    dialog.showModal();
    dialog.querySelector('button')?.focus();
  });
}

// A closed dialog stays in the top layer during its CSS exit transition.
export function removeAfterClose(dialog) {
  dialog.inert = true;
  Promise.allSettled(dialog.getAnimations().map(effect => effect.finished)).then(() => dialog.remove());
}
