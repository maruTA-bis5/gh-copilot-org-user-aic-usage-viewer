package io.github.marutabis5.copilotviewer.domain.model;

/**
 * Identifies the source from which usage data was retrieved.
 */
public enum UsageDataSource {
    /** Fetched live from the GitHub API. */
    API,
    /** Loaded from the PostgreSQL cache database. */
    DATABASE
}
