-- Unicode White_Space plus the four control separators stripped by Java.
-- POSIX space classes vary by locale and can miss non-breaking spaces.
CREATE FUNCTION contact_has_value(text) RETURNS boolean
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT btrim($1,
        U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\0085\00A0\1680' ||
        U&'\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000'
    ) <> ''
$$;

-- Keep existing rows available for owner correction. Enforce all new writes immediately.
ALTER TABLE user_contacts ADD CONSTRAINT contact_value_not_blank
    CHECK (contact_has_value(contact_value)) NOT VALID;
