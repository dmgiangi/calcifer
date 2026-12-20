const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { mkdtemp, readFile, rm } = require('node:fs/promises');
const https = require('node:https');
const os = require('node:os');
const path = require('node:path');
const { chromium, devices } = require(process.env.HIBI_PLAYWRIGHT || 'playwright');

const api = 'https://api.hibi.calcifer.tech';
const site = 'https://hibi.calcifer.tech';
const account = `${site}/delete-account`;
const loginUrl = `${api}/api/v1/account-deletion/web/login`;
const local = new URL(process.argv[2]);
assert.equal(local.protocol, 'http:');
assert.equal(local.hostname, '127.0.0.1');
const callbackRoute = '/api/v1/account-deletion/web/callback';
const grantCookie = '__Host-hibi-delete-session';

async function serve(request, response, state) {
  const origin = `https://${request.headers.host}`;
  const url = new URL(request.url, origin);
  if (origin === site) {
    const file = url.pathname === '/' ? 'hibi.html'
      : url.pathname === '/delete-account' ? 'delete-account.html' : url.pathname.slice(1);
    if (/^(?:hibi\.html|delete-account\.html|assets\/delete-account-[\w-]+\.(?:js|css))$/.test(file)) {
      const type = file.endsWith('.html') ? 'text/html' : file.endsWith('.js') ? 'text/javascript' : 'text/css';
      return response.writeHead(200, { 'content-type': type }).end(await readFile(path.join(process.env.HIBI_BROWSER_ASSETS, file)));
    }
  } else if (origin === api && [callbackRoute, '/api/v1/account-deletion/web/login', '/api/v1/account-deletion/web/session', '/api/v1/account'].includes(url.pathname)) {
    const deleting = request.method === 'DELETE';
    if (deleting) state.deletionRequests++;
    const headers = new Headers();
    for (const name of ['origin', 'cookie', 'access-control-request-method']) {
      if (request.headers[name]) headers.set(name, request.headers[name]);
    }
    const result = await fetch(`${local.origin}${url.pathname}${url.search}`, { method: request.method, headers, redirect: 'manual' });
    if (deleting && state.scenario === 'unknown') {
      assert.equal(result.status, 204);
      state.committed = true;
      return response.writeHead(502, {
        'access-control-allow-origin': result.headers.get('access-control-allow-origin'),
        'access-control-allow-credentials': result.headers.get('access-control-allow-credentials'),
      }).end();
    }
    for (const [name, value] of result.headers) {
      if (!['connection', 'content-length', 'set-cookie', 'transfer-encoding'].includes(name)) response.setHeader(name, value);
    }
    const cookies = result.headers.getSetCookie();
    if (cookies.length) response.setHeader('set-cookie', cookies);
    return response.writeHead(result.status).end(Buffer.from(await result.arrayBuffer()));
  } else if (origin === 'https://accounts.google.com' && url.pathname === '/o/oauth2/v2/auth') {
    const redirect = url.searchParams.get('redirect_uri');
    assert.equal(redirect, api + callbackRoute);
    const result = await fetch(`${local.origin}/__browser_code`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ subject: state.subject, challenge: url.searchParams.get('code_challenge'), nonce: url.searchParams.get('nonce') }),
    });
    const { code } = await result.json();
    return response.writeHead(303, { location: `${redirect}?${new URLSearchParams({ code, state: url.searchParams.get('state') })}` }).end();
  }
  return response.writeHead(404).end();
}

async function checkDeniedSignIn(page, context) {
  const status = page.getByRole('status');
  await status.getByText('Non siamo riusciti ad accedere a un account Hibi attivo.').waitFor();
  await status.getByText('Se hai già cancellato il tuo account Hibi, non devi fare altro.', { exact: false }).waitFor();
  await page.getByRole('link', { name: 'Accedi con Google', exact: true }).waitFor();
  assert.equal(await page.getByRole('button', { name: 'Cancella account', exact: true }).count(), 0);
  assert.equal((await context.cookies(api)).some(cookie => cookie.name === grantCookie), false);
}

async function check(browser, profile, scenario, state) {
  const context = await browser.newContext({
    ...(profile === 'mobile' ? devices['Pixel 7'] : { viewport: { width: 1440, height: 900 } }),
    ignoreHTTPSErrors: true,
  });
  const direct = scenario === 'expired';
  let stage = direct ? 'load direct account page' : 'load home';
  Object.assign(state, { scenario, subject: `${profile}-${scenario}-browser`, deletionRequests: 0, committed: false });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(10000);
    await page.goto(direct ? account : site, { waitUntil: 'domcontentloaded' });
    const entry = page.getByRole('link', { name: direct ? 'Accedi con Google' : 'Accedi', exact: true });
    assert.equal(await entry.getAttribute('href'), loginUrl);
    assert.equal(state.deletionRequests, 0);
    stage = 'complete synthetic Google login';
    await entry.focus();
    await entry.press('Enter');
    if (scenario === 'unbound') {
      await checkDeniedSignIn(page, context);
      assert.equal(state.deletionRequests, 0);
      return;
    }
    const main = page.getByRole('main');
    const deletion = main.getByRole('button', { name: 'Cancella account', exact: true });
    await deletion.waitFor();
    assert.equal(page.url(), account);
    assert.deepEqual(await main.getByRole('button').allTextContents(), ['Cancella account']);
    assert.equal(await main.getByRole('link').count(), 0);
    assert.equal(await page.getByRole('link', { name: /^Accedi/ }).count(), 0);
    assert.equal(state.deletionRequests, 0);
    const grant = (await context.cookies(api)).find(cookie => cookie.name === grantCookie);
    assert.ok(grant?.httpOnly && grant.secure && grant.sameSite === 'Strict');
    assert.equal(await page.evaluate(() => document.cookie + localStorage.length + sessionStorage.length), '00');
    stage = 'cancel then confirm';
    await deletion.click();
    const cancel = page.getByRole('button', { name: 'Annulla' });
    assert.equal(await cancel.evaluate(element => element === document.activeElement), true);
    await cancel.click();
    await deletion.waitFor();
    assert.equal(state.deletionRequests, 0);
    if (scenario === 'expired') {
      const result = await fetch(`${local.origin}/__browser_expire`, { method: 'POST' });
      assert.equal(result.status, 204);
    }
    await deletion.click();
    await page.getByRole('button', { name: 'Conferma cancellazione' }).evaluate(button => {
      button.click();
      button.click();
    });
    if (scenario === 'expired') {
      await page.getByText('La sessione è scaduta. Accedi di nuovo per continuare.').waitFor();
      await main.getByRole('link', { name: 'Accedi con Google', exact: true }).waitFor();
    } else if (scenario === 'unknown') {
      await page.getByRole('link', { name: 'Contatta il supporto' }).waitFor();
      await page.getByText('Non è stato possibile confermare la cancellazione.', { exact: false }).waitFor();
      assert.equal(state.committed, true);
    } else {
      await page.getByText('L’account Hibi è stato cancellato.').waitFor();
      assert.equal((await context.cookies(api)).some(cookie => cookie.name === grantCookie), false);
    }
    assert.equal(await deletion.count(), 0);
    assert.equal(state.deletionRequests, 1, 'confirmation must send one DELETE');
    assert.equal(page.url(), account);
    if (scenario === 'success') {
      stage = 'sign in again after deletion';
      await page.goto(site, { waitUntil: 'domcontentloaded' });
      await page.getByRole('link', { name: 'Accedi', exact: true }).click();
      await checkDeniedSignIn(page, context);
      assert.equal(state.deletionRequests, 1, 'signing in again must not send another DELETE');
    }
  } catch (error) {
    const detail = error.code === 'ERR_ASSERTION' ? `: ${error.message}` : '';
    throw new Error(`${profile}/${scenario}: ${stage}: ${error.name}${detail}`);
  } finally {
    await context.close();
  }
}

(async () => {
  const tmp = await mkdtemp(path.join(os.tmpdir(), 'hibi-browser-'));
  let server;
  let browser;
  try {
    const cert = path.join(tmp, 'cert');
    const key = path.join(tmp, 'key');
    execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1', '-subj', '/CN=Hibi browser fixture', '-keyout', key, '-out', cert], { stdio: 'ignore' });
    const state = {};
    server = https.createServer({ cert: await readFile(cert), key: await readFile(key) }, (request, response) => {
      serve(request, response, state).catch(() => { response.destroy(); });
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    browser = await chromium.launch({ args: ['--no-proxy-server', `--host-resolver-rules=MAP * 127.0.0.1:${server.address().port}`] });
    for (const profile of ['desktop', 'mobile']) {
      for (const scenario of ['unbound', 'expired', 'unknown', 'success']) {
        await check(browser, profile, scenario, state);
        console.log(`${profile}: ${scenario} passed`);
      }
    }
  } finally {
    await browser?.close();
    server?.close();
    await rm(tmp, { recursive: true });
  }
})().catch(error => { console.error(error.message); process.exitCode = 1; });
