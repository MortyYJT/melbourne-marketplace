// Sign in / create account, in one dialog. Resolves true when the visitor ends up signed in.
import {h} from '../dom.js';
import {session} from '../session.js';
import {friendly} from '../api.js';
import {toast} from './toast.js';
import {t} from '../i18n/index.js';

let open = null;

function field(label, name, attrs, hint) {
  return h('label', {class: 'field'}, label, h('input', {class: 'input', name, required: true, ...attrs}), hint && h('span', {class: 'field__hint'}, hint));
}

export function openAuth({mode = 'signin', reason = ''} = {}) {
  if (open) return open;
  return open = new Promise(resolve => {
    let signedIn = false;
    const dialog = h('dialog', {class: 'dialog', 'aria-labelledby': 'auth-title'});
    const error = h('p', {class: 'form-error', role: 'alert', hidden: true});
    const body = h('div');
    let current = mode;

    const close = () => dialog.close();
    const tab = (id, label) => h('button', {type: 'button', 'aria-pressed': String(current === id), onclick: () => { current = id; draw(); }}, label);

    function draw() {
      error.hidden = true;
      const signin = current === 'signin';
      const form = h('form', {class: 'stack', novalidate: false, onsubmit: async event => {
        event.preventDefault();
        const submit = form.querySelector('button[type=submit]');
        const values = Object.fromEntries(new FormData(form));
        submit.setAttribute('aria-busy', 'true'); submit.disabled = true; error.hidden = true;
        try {
          if (signin) await session.signIn(values.email, values.password);
          else await session.register(values.displayName, values.email, values.password);
          signedIn = true; close(); toast(signin ? t('toast.welcome') : t('toast.accountReady'));
        } catch (e) {
          error.textContent = signin && (e.status === 401 || e.status === 400) ? t('auth.badCredentials')
            : !signin && e.status === 409 ? t('auth.exists') : friendly(e);
          error.hidden = false;
        } finally { submit.removeAttribute('aria-busy'); submit.disabled = false; }
      }},
        !signin && field(t('auth.displayName'), 'displayName', {maxLength: 80, autocomplete: 'nickname'}, t('auth.displayNameHint')),
        field(t('auth.email'), 'email', {type: 'email', autocomplete: 'username'}),
        field(t('auth.password'), 'password', signin ? {type: 'password', autocomplete: 'current-password'} : {type: 'password', minLength: 8, maxLength: 72, autocomplete: 'new-password'}, signin ? '' : t('auth.passwordHint')),
        error,
        h('button', {class: 'btn btn--primary btn--block', type: 'submit'}, signin ? t('auth.signin') : t('auth.createAccount')));
      body.replaceChildren(h('div', {class: 'tabs', role: 'group', 'aria-label': t('auth.welcome')}, tab('signin', t('auth.signin')), tab('register', t('auth.register'))), form);
      form.querySelector('input')?.focus();
    }

    dialog.append(
      h('div', {class: 'dialog__head'}, h('h2', {id: 'auth-title'}, reason || t('auth.welcome')),
        h('button', {class: 'btn btn--quiet icon-btn', type: 'button', 'aria-label': t('auth.close'), onclick: close}, '✕')),
      body);
    const opener = document.activeElement;
    dialog.addEventListener('close', () => {
      dialog.remove(); open = null; resolve(signedIn);
      // Give focus back to what opened the dialog; if the sign-in redrew it away, start at the page content.
      queueMicrotask(() => { if (opener?.isConnected && !signedIn) opener.focus(); else if (signedIn) (document.querySelector('[data-fid=account]') || document.querySelector('#main'))?.focus(); });
    });
    // Close on a click that both starts and ends on the backdrop, not on a drag that began inside the dialog.
    let downOnBackdrop = false;
    dialog.addEventListener('pointerdown', event => { downOnBackdrop = event.target === dialog; });
    dialog.addEventListener('pointerup', event => { if (downOnBackdrop && event.target === dialog) close(); downOnBackdrop = false; });
    document.body.append(dialog);
    draw();
    dialog.showModal();
  });
}
