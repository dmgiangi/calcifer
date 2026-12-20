# Hibi — Scheda principale di Google Play / Main Store Listing

In Play Console, apri Aumenta il numero di utenti > Presenza nello Store > Scheda principale dello Store. Usa la lingua predefinita già impostata e aggiungi l’altra traduzione (Italiano: it-IT; Inglese, Stati Uniti: en-US). Copia solo il contenuto dei campi. Le impostazioni e i contatti sono comuni alle due lingue.

## ITALIANO — it-IT

### Nome dell’app (max 30 caratteri)

Hibi

### Descrizione breve (max 80 caratteri)

Spazi condivisi per organizzare insieme le cose di tutti i giorni.

### Descrizione completa (max 4.000 caratteri)

Hibi riunisce in uno spazio le informazioni che servono a più persone. Puoi creare uno spazio per la famiglia, uno per i coinquilini e altri per i gruppi con cui ti organizzi. Invita le persone interessate: ogni gruppo ha il suo posto per quello che condivide.
Si parte dalle liste della spesa. In ogni spazio puoi creare una lista per il supermercato e un’altra per il mercato, scegliere gli articoli dal catalogo o aggiungerli a mano, con quantità e note. Tutti i membri dello spazio possono consultare e aggiornare le stesse liste, così chi va a fare la spesa sa cosa serve.
L’app è disponibile in italiano e inglese. Per accedere serve un account Google. Al momento l’accesso è riservato agli utenti autorizzati.

## ENGLISH — en-US

### App name (max 30 characters)

Hibi

### Short description (max 80 characters)

Shared spaces for organizing everyday life together.

### Full description (max 4,000 characters)

Hibi gives each group a place for the information they need to share. Create one space for your family, another for your roommates, or one for any group you coordinate with. Invite the people who need to be in each space and keep each group’s information separate.
Grocery lists are the first feature. In each space, you can keep one list for the supermarket and another for the market, pick items from the catalog or add your own, and include quantities and notes. Everyone in the space can view and update the same lists, so whoever goes shopping knows what to pick up.
The app is available in English and Italian. A Google account is required to sign in. Access is currently limited to approved users.

## IMPOSTAZIONI COMUNI / SHARED SETTINGS

- Tipo / App type: App
- Categoria / Category: Shopping
- Tag / Tags: seleziona «Liste della spesa» / «Shopping list» solo se presente tra i tag predefiniti; altrimenti lascia vuoto.
- Email di assistenza / Support email: dem.gianluigi@gmail.com
- Sito web / Website: https://hibi.calcifer.tech/
- Telefono / Phone: lascia vuoto / leave blank (facoltativo / optional)
- Sviluppatore mostrato / Displayed developer: Calcifer Studio (nome del progetto sul sito di Hibi; verifica che coincida con il profilo sviluppatore Play, non è un campo localizzato della scheda).
- Pagina di assistenza / Support page: https://hibi.calcifer.tech/support
- Norme sulla privacy / Privacy policy: https://hibi.calcifer.tech/privacy (in Contenuti app / App content, non nella descrizione dello Store).

## GRAFICA / GRAPHICS

Carica gli asset da [`it-IT/`](it-IT/) e [`en-US/`](en-US/) nella lingua corrispondente. Le schermate sono state catturate su un emulatore dai test Android di Hibi, con il tema Forest in modalità chiara e dati di esempio.

### Icona dell’app / App icon

Carica `app-icon.png` dalla cartella della lingua: PNG a 32 bit con alpha, 512 × 512 px, massimo 1.024 KB.
Testo alternativo IT: Simbolo Hibi a forma di porta aperta su fondo verde.
Alt text EN: Hibi’s open doorway symbol on a green background.

### Immagine in primo piano / Feature graphic

Carica `feature-graphic.png` dalla cartella della lingua: PNG a 24 bit senza alpha, 1024 × 500 px.
Testo alternativo IT: Spazi condivisi: si parte dalla spesa, con una lista di esempio aperta in Hibi.
Alt text EN: Shared spaces start with grocery lists, with a sample list open in Hibi.

### Screenshot del telefono / Phone screenshots

Carica i quattro screenshot da `screenshots/` nella cartella della lingua: PNG a 24 bit senza alpha, 1080 × 1920 px.
Ordine consigliato e testi alternativi:
1. `01-spaces.png` — IT: Menu degli spazi condivisi con Casa e Amici.
   EN: Shared spaces menu with Home and Friends.
2. `02-list.png` — IT: Articoli di un carrello con quantità e note.
   EN: Items in a shopping list, with quantities and notes.
3. `03-search.png` — IT: Ricerca di un articolo con suggerimenti dal catalogo.
   EN: Item search with suggestions from the catalog.
4. `04-quantity.png` — IT: Aggiunta di un articolo con scelta della quantità.
   EN: Adding an item and choosing its quantity.

Screenshot per tablet da 7 e 10 pollici, Chromebook, pieghevoli e altri dispositivi / Tablet, Chromebook, foldable, and other device screenshots: lascia vuoti per questa scheda telefono. Se la Console richiede asset per una configurazione distribuita, usa acquisizioni reali per quel dispositivo, non screenshot del telefono ridimensionati.
Video di anteprima / Preview video (URL YouTube): lascia vuoto / leave blank (facoltativo / optional).

Riferimenti ufficiali / Official references: [Campi e limiti / Listing fields and limits](https://support.google.com/googleplay/android-developer/answer/9859152?hl=it), [Categorie e tag / Categories and tags](https://support.google.com/googleplay/android-developer/answer/9859673?hl=it), [Risorse grafiche / Graphic assets](https://support.google.com/googleplay/android-developer/answer/9866151?hl=it).

## Regenerating phone screenshots

Use the dedicated [`hibi-api36` profile](../README.md#dedicated-emulator-profiles) (Android 16, revision 7, Pixel 2, 1080 × 1920 at 420 dpi, font scale 1.0). Boot with `-no-snapshot -gpu swiftshader`. Leave the system in English (US) with gesture navigation, unlocked at Home after setup, without the integration APKs installed. The task renders both app locales independently. It disables network and animations on the selected disposable emulator and installs and removes only the fixture APKs. No account or release signing credentials are needed. Warm the Gradle and SDK dependencies beforehand for offline operation.

From `app/hibi/android/`, replacing the example serial with that of the disposable AVD:

```sh
./gradlew --offline :app:capturePlayStoreScreenshots \
  -PhibiEmulatorSerial=emulator-5560 -PhibiAvdProfile=hibi-api36
```

The task writes eight candidates to `app/build/outputs/play-store-screenshots/`. Use them only if the Gradle capture command ends with `BUILD SUCCESSFUL`: if the command fails before the task can clear the output, PNGs from an earlier run may still be on disk. The task publishes a new set only after both captures succeed. It does not change the listing, the icon or the feature graphics. Review all four images in each locale, then copy the approved PNGs into `play-store-assets/<locale>/screenshots/` before uploading them manually.

For a reproducibility check, copy the first candidate directory to a temporary location, restart the AVD without a snapshot, repeat the same command with the same APKs and compare the two directories with `diff -r`. All eight PNGs matched after a cold restart on Linux x86-64 with Gradle 9.9.3, Temurin 25.0.2+10 (PNG encoder), Emulator 37.3.10.0 (build 16970787), Platform-Tools 37.0.1 and the revision-7 Android 16 image (`BE2A.250530.026.F3` / `13894323`) using SwiftShader 4.0.0.1. Compare both locales after toolchain updates.
