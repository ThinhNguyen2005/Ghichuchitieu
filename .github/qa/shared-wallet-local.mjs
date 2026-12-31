import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';

const status = JSON.parse(readFileSync(process.argv[2], 'utf8'));
const url = new URL(status.API_URL);
assert.equal(url.protocol, 'http:');
assert.ok(['127.0.0.1', 'localhost'].includes(url.hostname));
assert.equal(url.port, '54321');
assert.equal(url.pathname, '/');
assert.ok(!url.username && !url.password && !url.search && !url.hash);
const key = status.ANON_KEY;
assert.ok(typeof key === 'string' && key.length > 0);

// Use real Auth-issued bearer tokens, never service-role credentials.
async function request(path, {token, method = 'GET', body, prefer, expected = 200} = {}) {
    const res = await fetch(new URL(path, url), {
        method,
        redirect: 'error',
        headers: {
            apikey: key,
            ...(token ? {Authorization: 'Bearer ' + token} : {}),
            ...(body ? {'Content-Type': 'application/json'} : {}),
            ...(prefer ? {Prefer: prefer} : {}),
        },
        ...(body ? {body: JSON.stringify(body)} : {}),
    });
    const raw = await res.text();
    const accepted = Array.isArray(expected) ? expected : [expected];
    assert.ok(accepted.includes(res.status), `${method} ${path.split('?')[0]}: expected ${accepted}, got ${res.status}`);
    return raw ? JSON.parse(raw) : null;
}
const uid = randomUUID();
async function account(label) {
    const email = `${label}-${uid}@example.com`;
    const password = randomUUID() + 'A1!';
    await request('/auth/v1/signup', {method:'POST', body:{email, password}});
    const result = await request('/auth/v1/token?grant_type=password', {method:'POST', body:{email, password}});
    assert.ok(result.access_token && result.user.id);
    return {token: result.access_token, id: result.user.id};
}

const owner = await account('owner');
const editor = await account('editor');
assert.notEqual(owner.id, editor.id);
const [wallet] = await request('/rest/v1/shared_wallets', {
    token: owner.token, method:'POST', body:{name:'Synthetic QA wallet'}, prefer:'return=representation', expected:201,
});
const list = '/rest/v1/shared_transactions?wallet_id=eq.' + wallet.id;
assert.deepEqual(await request(list, {token: editor.token}), []);
const code = randomUUID().replaceAll('-', '').slice(0, 12).toUpperCase();
await request('/rest/v1/shared_wallet_invites', {
    token: owner.token, method:'POST', body:{code, wallet_id:wallet.id, role:'EDITOR', expires_at: new Date(Date.now()+600_000).toISOString()}, expected:201,
});
const joined = await request('/rest/v1/rpc/join_shared_wallet', {
    token:editor.token, method:'POST', body:{invite_code:code, p_display_name:'QA editor'},
});
assert.equal(joined[0].role, 'EDITOR');
assert.equal(joined[0].wallet_id, wallet.id);

const payload = {operation_id:randomUUID(), wallet_id:wallet.id, created_by_name:'QA editor',
    type:'EXPENSE', amount_minor:123456, category_id:'FOOD', note:'offline replay', occurred_at:new Date().toISOString()};
async function upsert(token, data, expected = [200,201]) {
    return request('/rest/v1/shared_transactions?on_conflict=operation_id', {
        token, method:'POST', body:data, prefer:'resolution=merge-duplicates,return=representation', expected,
    });
}
const [first] = await upsert(editor.token, payload);
const [replayed] = await upsert(editor.token, payload);
assert.equal(replayed.id, first.id);
const rows = await request(list, {token:owner.token});
assert.equal(rows.length, 1);
assert.equal(rows[0].amount_minor, payload.amount_minor);
assert.equal(rows[0].created_by, editor.id);
console.log('PASS real Auth + idempotent PostgREST replay');

const removed = await request('/rest/v1/shared_wallet_members?wallet_id=eq.'+wallet.id+'&user_id=eq.'+editor.id, {
    token:owner.token, method:'DELETE', prefer:'return=representation', expected:200,
});
assert.equal(removed.length, 1);
assert.equal(removed[0].user_id, editor.id);
assert.equal(removed[0].wallet_id, wallet.id);
assert.deepEqual(await request(list, {token:editor.token}), []);
// Same outstanding operation and a brand new one must be rejected after membership removal.
for (const attempt of [{...payload,note:'must not change'}, {...payload,operation_id:randomUUID()}]) {
    await upsert(editor.token, attempt, [403]);
}
const after = await request(list, {token:owner.token});
assert.equal(after.length, 1);
assert.equal(after[0].id, first.id);
assert.equal(after[0].note, payload.note);
assert.equal(after[0].amount_minor, payload.amount_minor);
console.log('PASS membership revocation blocks stale replay and new transaction using existing JWT');

// A legitimate membership restoration permits a deliberate retry of the same
// operation. It must not create a duplicate or change its financial contents.
const retryInvite = randomUUID().replaceAll('-', '').slice(0, 12).toUpperCase();
await request('/rest/v1/shared_wallet_invites', {
    token: owner.token, method:'POST', body:{
        code: retryInvite, wallet_id: wallet.id, role:'EDITOR',
        expires_at: new Date(Date.now()+600_000).toISOString(),
    }, expected:201,
});
const rejoined = await request('/rest/v1/rpc/join_shared_wallet', {
    token:editor.token, method:'POST', body:{invite_code:retryInvite, p_display_name:'QA editor'},
});
assert.equal(rejoined[0].role, 'EDITOR');
assert.equal(rejoined[0].wallet_id, wallet.id);
const [retried] = await upsert(editor.token, payload);
assert.equal(retried.id, first.id);
assert.equal(retried.operation_id, payload.operation_id);
assert.equal(retried.amount_minor, payload.amount_minor);
const finalRows = await request(list, {token:owner.token});
assert.equal(finalRows.length, 1);
assert.equal(finalRows[0].id, first.id);
assert.equal(finalRows[0].created_by, editor.id);
assert.equal(finalRows[0].amount_minor, payload.amount_minor);
assert.equal(finalRows[0].note, payload.note);
console.log('PASS rejoined member explicit same-operation retry preserves one ledger row');
