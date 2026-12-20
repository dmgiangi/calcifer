import type { ReactNode } from 'react';
import { signInUrl } from './account-routes.ts';

const links = [
  ['/support', 'Support'],
  ['/privacy', 'Privacy'],
] as const;

type Portal = { portal: boolean };

function Layout({ path, portal, children }: Portal & { path: string; children: ReactNode }) {
  return <>
    <header className="masthead wrap">
      <a className="brand" href="/" aria-current={path === '/' ? 'page' : undefined}>Hibi</a>
      <nav aria-label="Hibi">
        {links.map(([href, label]) => <a key={href} href={href} aria-current={path === href ? 'page' : undefined}>{label}</a>)}
        {portal && <a className="button" href={signInUrl} lang="it">Accedi</a>}
      </nav>
    </header>
    <main className={path === '/' ? 'wrap' : 'wrap prose'}>{children}</main>
    <footer className="wrap footer"><a href="https://calcifer.tech/">Calcifer Studio</a></footer>
  </>;
}

function Home({ portal }: Portal) {
  return <Layout path="/" portal={portal}>
    <section className="hero">
      <p className="eyebrow">Shopping, together</p>
      <h1>One list for the whole household.</h1>
      <p className="lede">Hibi is an Android app for making shopping lists with the people you shop with. Add what you need, include a quantity or note, and keep everyone on the same list.</p>
    </section>
    <section className="panel" aria-labelledby="features-title">
      <h2 id="features-title">Make the list yours</h2>
      <ul className="features">
        <li><strong>Share a space.</strong> Invite the people you want to shop with.</li>
        <li><strong>Keep lists separate.</strong> Use different carts for different shops or trips.</li>
        <li><strong>Add items quickly.</strong> Pick a catalog suggestion or write your own.</li>
      </ul>
      <p>Hibi is currently available to approved users only.</p>
      <a className="button" href="/support">Get Hibi support</a>
    </section>
  </Layout>;
}

function Support({ portal }: Portal) {
  return <Layout path="/support" portal={portal}>
    <h1>Hibi support</h1>
    <p>For help with Hibi, email Calcifer Studio at <a href="mailto:dem.gianluigi@gmail.com">dem.gianluigi@gmail.com</a>.</p>
    <p>For a bug report, include your Hibi version, Android version, and what you expected to happen. Do not send passwords, sign-in links, invitation codes, or screenshots that show private shopping data.</p>
    <p>See the <a href="/privacy">Hibi privacy notice</a> for what happens to your data.{portal && ' If you cannot verify your account or need help with a deletion request, use the support address above.'}</p>
  </Layout>;
}

function Privacy({ portal }: Portal) {
  return <Layout path="/privacy" portal={portal}>
    <h1>Hibi privacy notice</h1>
    <p>This notice describes the Hibi Android app and its service, operated by Calcifer Studio. The public pages do not require an account and do not use analytics scripts.{portal && <> Signing in to the <a href="/delete-account">Hibi web app</a> uses short-lived cookies to verify your Google identity. The only action available after signing in is deleting your Hibi account.</>}</p>
    <h2>Sign-in and account</h2>
    <p>Hibi uses Android Credential Manager for Sign in with Google. The app sends a Google ID token (a sign-in assertion) to the Hibi server, which verifies it. Hibi uses the verified issuer and subject (the provider and its account identifier) to associate the sign-in with an internal Hibi account, not your email address. When registration is open, the first verified Google sign-in creates a new Hibi account. This does not transfer spaces or shopping lists from a previous Calcifer account or give you access to anyone else&apos;s data.</p>
    <p>Google verifies your identity. Hibi does not receive your Google password, request access to Google services or obtain Google refresh tokens through this sign-in. Hibi issues its own access and refresh credentials. The app keeps the access credential in memory and stores the Hibi refresh credential on your device, encrypted using Android Keystore, so it can renew your Hibi session.</p>
    <h2>Shared shopping data</h2>
    <p>Hibi stores your spaces, membership and invitation records, carts and their items, quantities and notes. Active members of a space can read its shared shopping lists. Personal cart order is stored for your account. Invitation codes expire after seven days if unused and can be revoked sooner.</p>
    <h2>Hosting, diagnostics and retention</h2>
    <p>The Hibi database is hosted on Calcifer Studio’s cloud server. The operator uses service diagnostics to troubleshoot and maintain availability. Encrypted database backups are stored in Microsoft Azure; the backup policy keeps seven daily snapshots for recovery.</p>
    <p>Ordinary shopping item removal archives the item for restricted operator access rather than erasing it. Those archives have no scheduled purge.</p>
    {portal && <>
    <h2>Account deletion</h2>
    <p>When Hibi confirms an account deletion, it removes sign-in links and personal cart order from its active database, ends memberships, revokes Hibi sessions and pending invitations you issued, and removes archived items you authored. It does not delete your Google account.</p>
    <p>A space with no active members is deleted with its lists and archives. If other members remain, shared lists keep verified catalog names and structured quantities. Attributable free-text names, quantities and notes are removed. Shared history can keep an internal account reference while it is needed; that reference cannot sign in or identify a profile. Hibi cannot reliably identify who wrote older unattributed text or shared space and cart names. Contact support about personal information in those records.</p>
    <p>The seven daily database snapshots may contain deleted data until they expire. If Hibi must recover from serious data loss using a backup taken before your deletion, your Hibi account or related data may reappear. Deletions made after that backup are not automatically reapplied. If this happens, you can request deletion again or contact support.</p>
    </>}
    <h2>Support and privacy requests</h2>
    <p>For questions or requests about your data, email Calcifer Studio at <a href="mailto:dem.gianluigi@gmail.com">dem.gianluigi@gmail.com</a>. This mailbox is hosted by Gmail. The operator uses the information you send to respond to your request. Do not include passwords, sign-in links, or invitation codes.</p>
  </Layout>;
}

export const publicPages = { 'hibi.html': Home, 'support.html': Support, 'privacy.html': Privacy };
