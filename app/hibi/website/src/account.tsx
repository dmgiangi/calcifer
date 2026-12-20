import { useEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { api, signInUrl, web } from './account-routes.ts';
import '../site.css';
const loginFailed = new URLSearchParams(location.search).get('login') === 'failed';

type Phase = 'checking' | 'signed-out' | 'signed-in' | 'deleting' | 'deleted' | 'expired' | 'unavailable' | 'unknown';

const messages: Partial<Record<Phase, string>> = {
  checking: 'Verifica della sessione…',
  deleting: 'Cancellazione in corso…',
  deleted: 'L’account Hibi è stato cancellato.',
  expired: 'La sessione è scaduta. Accedi di nuovo per continuare.',
  unavailable: 'Non è stato possibile verificare la sessione. Riprova più tardi.',
  unknown: 'Non è stato possibile confermare la cancellazione. Non inviare un’altra richiesta: contatta il supporto.',
};

function Account() {
  const [phase, setPhase] = useState<Phase>('checking');
  const dialog = useRef<HTMLDialogElement>(null);
  const cancel = useRef<HTMLButtonElement>(null);
  const submitted = useRef(false);

  useEffect(() => {
    const controller = new AbortController();
    fetch(`${web}/session`, { credentials: 'include', cache: 'no-store', signal: controller.signal })
      .then(({ status }) => setPhase(status === 204 ? 'signed-in' : status === 401 ? 'signed-out' : 'unavailable'))
      .catch(() => { if (!controller.signal.aborted) setPhase('unavailable'); });
    return () => controller.abort();
  }, []);

  function confirm() {
    dialog.current?.showModal();
    cancel.current?.focus();
  }

  async function remove() {
    if (phase !== 'signed-in' || submitted.current) return;
    submitted.current = true;
    dialog.current?.close();
    setPhase('deleting');
    try {
      const { status } = await fetch(`${api}/api/v1/account`, {
        method: 'DELETE', credentials: 'include', cache: 'no-store', redirect: 'error',
      });
      setPhase(status === 204 ? 'deleted' : status === 401 ? 'expired' : 'unknown');
    } catch {
      setPhase('unknown');
    }
  }

  return <>
    <div role="status" aria-atomic="true">
      {messages[phase] && <p>{messages[phase]}</p>}
      {phase === 'signed-out' && loginFailed && <>
        <p>Non siamo riusciti ad accedere a un account Hibi attivo.</p>
        <p>Se hai già cancellato il tuo account Hibi, non devi fare altro. Altrimenti, riprova con l’account Google che usi in Hibi.</p>
      </>}
    </div>
    {phase === 'signed-out' && !loginFailed && <p>Accedi con lo stesso account Google che usi in Hibi per cancellare il tuo account Hibi. Non serve installare l’app.</p>}
    {(phase === 'signed-out' || phase === 'expired' || phase === 'unavailable') &&
      <a className="button" href={signInUrl}>Accedi con Google</a>}
    {phase === 'unknown' && <a href="/support">Contatta il supporto</a>}
    {phase === 'signed-in' && <button className="button" onClick={confirm}>Cancella account</button>}
    <dialog ref={dialog} aria-labelledby="confirmation-title" aria-describedby="confirmation-description">
      <h2 id="confirmation-title">Confermi la cancellazione?</h2>
      <p id="confirmation-description">Perderai definitivamente l’account Hibi, l’accesso agli spazi e tutte le sessioni Hibi. Il tuo account Google non verrà cancellato. Consulta l’<a href="/privacy">informativa sulla privacy</a>.</p>
      <div className="account-actions">
        <button type="button" ref={cancel} onClick={() => dialog.current?.close()}>Annulla</button>
        <button type="button" className="button" onClick={remove}>Conferma cancellazione</button>
      </div>
    </dialog>
  </>;
}

createRoot(document.getElementById('account')!).render(<Account />);
