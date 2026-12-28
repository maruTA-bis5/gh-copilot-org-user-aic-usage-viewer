package io.github.marutabis5.copilotviewer.faces;

import jakarta.enterprise.inject.Model;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

@Model
public class Constants {

    static final String UNKNOWN_COMMIT = "unknown";
    private static final String GIT_COMMIT_ID_SHORT =
            loadGitCommitIdShort(Constants.class.getClassLoader(), "git.properties");

    static String loadGitCommitIdShort(ClassLoader classLoader, String resourceName) {
        try (InputStream in = classLoader.getResourceAsStream(resourceName)) {
            if (in == null) {
                return UNKNOWN_COMMIT;
            }
            var props = new Properties();
            props.load(in);
            String commit = props.getProperty("git.commit.id.describe-short");
            return commit == null || commit.isBlank() ? UNKNOWN_COMMIT : commit.trim();
        } catch (IOException e) {
            return UNKNOWN_COMMIT;
        }
    }

    public String getGitCommitIdShort() {
        return GIT_COMMIT_ID_SHORT;
    }
}
