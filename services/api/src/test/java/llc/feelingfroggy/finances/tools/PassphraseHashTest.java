package llc.feelingfroggy.finances.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;

@DisplayName("Hashing a passphrase for a reset")
class PassphraseHashTest {

    @Test
    @DisplayName("the hash is one sign-in accepts, and never the passphrase")
    void matchesWhatSignInChecks() {
        String hash = PassphraseHash.hash("a-long-enough-passphrase");
        assertThat(hash).startsWith("{bcrypt}").doesNotContain("a-long-enough-passphrase");
        var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        assertThat(encoder.matches("a-long-enough-passphrase", hash)).isTrue();
        assertThat(encoder.matches("a-long-enough-passphrasE", hash)).isFalse();
    }

    @Test
    @DisplayName("the length rule is setup's, and a refusal is a sentence")
    void lengthRule() {
        assertThatThrownBy(() -> PassphraseHash.hash("elevenchars"))
            .hasMessage("A passphrase is at least 12 characters.");
        assertThatThrownBy(() -> PassphraseHash.hash(null))
            .hasMessage("A passphrase is at least 12 characters.");
        assertThatThrownBy(() -> PassphraseHash.hash("x".repeat(201)))
            .hasMessage("A passphrase is at most 200 characters.");
        assertThat(PassphraseHash.hash("twelve chars")).startsWith("{bcrypt}");
    }
}
