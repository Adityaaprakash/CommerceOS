package com.commerceos.catalog.application;

import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/**
 * Strict Jackson 3 string deserializer rejecting non-string JSON scalars (such as JSON numbers
 * like {@code 7} or booleans) so {@link com.commerceos.catalog.domain.AddonType#NUMBER} values
 * must be supplied as explicit JSON strings preserving leading zeros (e.g., {@code "07"}).
 */
public final class StrictJsonStringDeserializer extends ValueDeserializer<String> {

    @Override
    public String deserialize(JsonParser p, DeserializationContext ctxt) throws JacksonException {
        JsonToken token = Objects.requireNonNull(p.currentToken(), "token must not be null");
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token != JsonToken.VALUE_STRING) {
            return (String) ctxt.handleUnexpectedToken(String.class, p);
        }
        return p.getValueAsString();
    }
}
