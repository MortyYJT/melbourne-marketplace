package com.melbournemarketplace.listing;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.*;

@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = CodePointLimit.Validator.class)
public @interface CodePointLimit {
    int max();
    String message() default "is too long";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};

    class Validator implements ConstraintValidator<CodePointLimit, String> {
        private int max;
        public void initialize(CodePointLimit constraint) { max = constraint.max(); }
        public boolean isValid(String value, ConstraintValidatorContext context) {
            // JSON Schema counts Unicode characters, not Java UTF-16 code units.
            return value == null || value.codePointCount(0, value.length()) <= max;
        }
    }
}
