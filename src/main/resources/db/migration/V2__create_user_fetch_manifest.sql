CREATE TABLE user_fetch_manifest (
    org VARCHAR(255) NOT NULL,
    login VARCHAR(255) NOT NULL,
    year_month VARCHAR(7) NOT NULL,
    fetched_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (org, login, year_month)
);
