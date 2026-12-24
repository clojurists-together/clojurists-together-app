ALTER TABLE members ADD COLUMN subscription_product TEXT;

UPDATE members
SET subscription_product = (
    SELECT json_extract(data, '$.items.data[0].price.product')
    FROM cashflow_stripe_subscriptions
    WHERE json_extract(data, '$.items.data[0].price.id') = members.subscription_plan
    LIMIT 1
)
WHERE subscription_plan IS NOT NULL;
