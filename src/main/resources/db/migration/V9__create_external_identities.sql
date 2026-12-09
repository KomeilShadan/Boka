CREATE TABLE external_identities (
    issuer text NOT NULL CHECK (length(issuer) > 0),
    subject text NOT NULL CHECK (length(subject) > 0),
    user_id uuid NOT NULL REFERENCES users(id),
    PRIMARY KEY (issuer, subject)
);
