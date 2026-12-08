package com.dataapi.common.validation;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Validates runtime request parameters against api_version.param_schema BEFORE rate limiting or quota reservation.
 */
public class ParamSchemaValidator {

    private final ObjectMapper objectMapper;

    public ParamSchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Data
    public static class ParamDef {
        private String name;
        /** STRING, INTEGER, NUMBER, BOOLEAN, ARRAY */
        private String type;
        private Boolean required;
        private String pattern;
        private Object defaultValue;
    }

    public void validateAndApplyDefaults(String paramSchemaJson, Map<String, Object> params) {
        if (paramSchemaJson == null || paramSchemaJson.isBlank()) {
            return;
        }
        List<ParamDef> defs;
        try {
            defs = objectMapper.readValue(paramSchemaJson, new TypeReference<>() {});
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Invalid param_schema definition: " + e.getMessage());
        }
        if (defs == null || defs.isEmpty()) {
            return;
        }
        for (ParamDef def : defs) {
            if (def.getName() == null || def.getName().isBlank()) continue;
            Object val = params.get(def.getName());
            if (val == null || (val instanceof String s && s.isBlank())) {
                if (def.getDefaultValue() != null) {
                    params.put(def.getName(), def.getDefaultValue());
                    val = def.getDefaultValue();
                } else if (Boolean.TRUE.equals(def.getRequired())) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "Missing required parameter: " + def.getName());
                } else {
                    continue;
                }
            }
            validateType(def, val);
            if (def.getPattern() != null && !def.getPattern().isBlank()) {
                if (!Pattern.compile(def.getPattern()).matcher(String.valueOf(val)).matches()) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "Parameter '" + def.getName() + "' does not match pattern " + def.getPattern());
                }
            }
        }
    }

    private void validateType(ParamDef def, Object val) {
        if (def.getType() == null || def.getType().isBlank()) return;
        String type = def.getType().toUpperCase(Locale.ROOT);
        switch (type) {
            case "STRING" -> { /* any scalar stringifiable */ }
            case "INTEGER" -> {
                try {
                    Long.parseLong(String.valueOf(val));
                } catch (NumberFormatException e) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "Parameter '" + def.getName() + "' must be INTEGER");
                }
            }
            case "NUMBER" -> {
                try {
                    Double.parseDouble(String.valueOf(val));
                } catch (NumberFormatException e) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "Parameter '" + def.getName() + "' must be NUMBER");
                }
            }
            case "BOOLEAN" -> {
                String s = String.valueOf(val).toLowerCase(Locale.ROOT);
                if (!"true".equals(s) && !"false".equals(s)) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "Parameter '" + def.getName() + "' must be BOOLEAN");
                }
            }
            case "ARRAY" -> {
                if (!(val instanceof Collection<?>)) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "Parameter '" + def.getName() + "' must be ARRAY");
                }
            }
            default -> { /* ignore custom types */ }
        }
    }
}
