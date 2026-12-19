package io.calcifer.hibi.demo;

import androidx.credentials.Credential;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;

// Google ID 1.2.1 uses newer Kotlin metadata than the app compiler. Use its public Java API.
final class HibiGoogleCredential {
    private HibiGoogleCredential() {}

    static GetCredentialRequest request(String audience, String nonce) {
        return new GetCredentialRequest.Builder().addCredentialOption(
            new GetSignInWithGoogleOption.Builder(audience).setNonce(nonce).build()
        ).build();
    }

    static String assertion(Credential response) {
        if (!(response instanceof CustomCredential)
                || !GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL.equals(response.getType())) return null;
        try {
            return GoogleIdTokenCredential.createFrom(response.getData()).getIdToken();
        } catch (Exception invalidResponse) {
            return null;
        }
    }
}
