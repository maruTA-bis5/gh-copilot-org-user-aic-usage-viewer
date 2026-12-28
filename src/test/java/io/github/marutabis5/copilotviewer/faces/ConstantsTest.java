package io.github.marutabis5.copilotviewer.faces;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ConstantsTest {

    @Test
    void loadGitCommitIdShort_returnsTrimmedCommitWhenPresent() {
        ClassLoader cl = classLoaderReturning("git.commit.id.describe-short= abc1234 \n");

        assertThat(Constants.loadGitCommitIdShort(cl, "git.properties"))
                .isEqualTo("abc1234");
    }

    @Test
    void loadGitCommitIdShort_returnsUnknownWhenResourceMissing() {
        ClassLoader cl = new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                return null;
            }
        };

        assertThat(Constants.loadGitCommitIdShort(cl, "git.properties"))
                .isEqualTo(Constants.UNKNOWN_COMMIT);
    }

    @Test
    void loadGitCommitIdShort_returnsUnknownWhenPropertyMissingOrBlank() {
        assertThat(Constants.loadGitCommitIdShort(classLoaderReturning("other=value\n"), "git.properties"))
                .isEqualTo(Constants.UNKNOWN_COMMIT);
        assertThat(Constants.loadGitCommitIdShort(
                classLoaderReturning("git.commit.id.describe-short=   \n"), "git.properties"))
                .isEqualTo(Constants.UNKNOWN_COMMIT);
    }

    @Test
    void loadGitCommitIdShort_returnsUnknownWhenStreamThrowsIoException() {
        ClassLoader cl = new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                return new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("simulated read error");
                    }
                };
            }
        };

        assertThat(Constants.loadGitCommitIdShort(cl, "git.properties"))
                .isEqualTo(Constants.UNKNOWN_COMMIT);
    }

    private static ClassLoader classLoaderReturning(String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        return new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                return new ByteArrayInputStream(bytes);
            }
        };
    }
}
