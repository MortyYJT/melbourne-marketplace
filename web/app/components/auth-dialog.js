// Sign in / create account, in one dialog. Resolves true when the visitor ends up signed in.
import {h} from '../dom.js';
import {session} from '../session.js';
import {friendly} from '../api.js';
import {toast} from './toast.js';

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
    const tab = (id, label) => h('button', {type: 'button', role: 'tab', 'aria-selected': String(current === id), onclick: () => { current = id; draw(); }}, label);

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
          signedIn = true; close(); toast(signin ? 'Welcome back.' : 'Your account is ready.');
        } catch (e) {
          error.textContent = signin && (e.status === 401 || e.status === 400) ? 'That email and password don’t match.'
            : !signin && e.status === 409 ? 'An account with that email already exists. Try signing in.' : friendly(e);
          error.hidden = false;
        } finally { submit.removeAttribute('aria-busy'); submit.disabled = false; }
      }},
        !signin && field('Display name', 'displayName', {maxLength: 80, autocomplete: 'nickname'}, 'Shown to people you trade with.'),
        field('Email', 'email', {type: 'email', autocomplete: 'username'}),
        field('Password', 'password', signin ? {type: 'password', autocomplete: 'current-password'} : {type: 'password', minLength: 8, maxLength: 72, autocomplete: 'new-password'}, signin ? '' : '8 to 72 characters.'),
        error,
        h('button', {class: 'btn btn--primary btn--block', type: 'submit'}, signin ? 'Sign in' : 'Create account'));
      body.replaceChildren(h('div', {class: 'tabs', role: 'tablist'}, tab('signin', 'Sign in'), tab('register', 'Create account')), form);
      form.querySelector('input')?.focus();
    }

    dialog.append(
      h('div', {class: 'dialog__head'}, h('h2', {id: 'auth-title'}, reason || 'Welcome'),
        h('button', {class: 'btn btn--quiet icon-btn', type: 'button', 'aria-label': 'Close', onclick: close}, '✕')),
      body);
    dialog.addEventListener('close', () => { dialog.remove(); open = null; resolve(signedIn); });
    dialog.addEventListener('click', event => { if (event.target === dialog) close(); });
    document.body.append(dialog);
    draw();
    dialog.showModal();
  });
}
