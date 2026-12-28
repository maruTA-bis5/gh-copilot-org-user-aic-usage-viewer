CREATE TABLE org_pool_usage (
    org VARCHAR(255) NOT NULL,
    year_month VARCHAR(7) NOT NULL,
    total_gross_quantity NUMERIC(30, 10) NOT NULL,
    total_discount_quantity NUMERIC(30, 10) NOT NULL,
    total_net_quantity NUMERIC(30, 10) NOT NULL,
    total_net_amount NUMERIC(30, 10) NOT NULL,
    additional_budget_credits NUMERIC(30, 10),
    prevent_further_usage BOOLEAN NOT NULL DEFAULT FALSE,
    fetched_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (org, year_month)
);
