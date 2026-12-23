package llc.feelingfroggy.finances.tools;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;

/**
 * Hashes a passphrase read from standard input, for {@code make reset-passphrase}.
 *
 * <p>The passphrase is lost and there is no email to send a link to, so recovery is what the
 * runbook always said it was: a new hash written to {@code app_user.password_hash} by someone who
 * can reach the database, which is the proof of ownership. This exists so that hash is made by the
 * same encoder sign-in checks against, under the same length rule as setup, instead of by whatever
 * bcrypt tool is on the machine.
 *
 * <p>Standard input, never an argument: an argument is visible in the process list and lands in
 * shell history. Nothing is started but this class — no application context, no database.
 */
public final class PassphraseHash {

    /** The rule {@code SetupController} holds a new account to. */
    static final int MIN = 12;
    static final int MAX = 200;

    private PassphraseHash() {
    }

    /** The stored form of a passphrase, or a refusal as an exception with a sentence. */
    static String hash(String passphrase) {
        if (passphrase == null || passphrase.length() < MIN) {
            throw new IllegalArgumentException("A passphrase is at least " + MIN + " characters.");
        }
        if (passphrase.length() > MAX) {
            throw new IllegalArgumentException("A passphrase is at most " + MAX + " characters.");
        }
        return PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(passphrase);
    }

    public static void main(String[] args) throws IOException {
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            System.out.println(hash(in.readLine()));
        } catch (IllegalArgumentException refused) {
            System.err.println(refused.getMessage());
            System.exit(2);
        }
    }
}
