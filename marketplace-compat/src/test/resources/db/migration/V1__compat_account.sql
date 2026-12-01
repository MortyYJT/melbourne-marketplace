CREATE TABLE compat_account (
    id bigint PRIMARY KEY,
    email varchar(255) NOT NULL UNIQUE
);
