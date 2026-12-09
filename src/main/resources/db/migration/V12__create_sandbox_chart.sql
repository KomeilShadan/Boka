CREATE TABLE gl_accounts (
    id uuid PRIMARY KEY,
    entity text NOT NULL CHECK (entity <> ''),
    currency varchar(3) NOT NULL CHECK (currency IN ('USD', 'EUR')),
    code varchar(40) NOT NULL,
    name text NOT NULL,
    type varchar(20) NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
    normal_side varchar(6) NOT NULL CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    active boolean NOT NULL DEFAULT true,
    valid_from date NOT NULL DEFAULT '2000-01-01',
    valid_until date,
    UNIQUE(entity, currency, code),
    CHECK (valid_until IS NULL OR valid_until > valid_from)
);

INSERT INTO gl_accounts(id, entity, currency, code, name, type, normal_side)
SELECT gen_random_uuid(), 'BOKA_SANDBOX', c.currency, a.code, a.name, a.type, a.normal_side
FROM (VALUES ('USD'), ('EUR')) AS c(currency)
CROSS JOIN (VALUES
    ('PROVIDER_CLEARING', 'Payment provider clearing', 'ASSET', 'DEBIT'),
    ('PROVIDER_PAYABLE', 'Appointment provider payable', 'LIABILITY', 'CREDIT'),
    ('REFUND_PAYABLE', 'Customer refund payable', 'LIABILITY', 'CREDIT'),
    ('BANK', 'Bank cash', 'ASSET', 'DEBIT'),
    ('FEES', 'Payment processing fees', 'EXPENSE', 'DEBIT'),
    ('COMMISSION', 'Commission revenue', 'REVENUE', 'CREDIT')
) AS a(code, name, type, normal_side);
