package com.melbournemarketplace.user;

import com.fasterxml.jackson.annotation.JsonSetter;
import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.*;

@ProfilePatch.Valid
public class ProfilePatch {
    private boolean namePresent;
    private boolean suburbPresent;
    private String displayName;
    private String defaultSuburb;

    @JsonSetter("displayName")
    public void setDisplayName(String value) {
        namePresent = true;
        displayName = value;
    }

    @JsonSetter("defaultSuburb")
    public void setDefaultSuburb(String value) {
        suburbPresent = true;
        defaultSuburb = value;
    }

    boolean namePresent() { return namePresent; }
    boolean suburbPresent() { return suburbPresent; }
    String displayName() { return displayName; }
    String defaultSuburb() { return defaultSuburb; }

    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @Constraint(validatedBy = Validator.class)
    public @interface Valid {
        String message() default "invalid profile fields";
        Class<?>[] groups() default {};
        Class<? extends Payload>[] payload() default {};
    }

    public static class Validator implements ConstraintValidator<Valid, ProfilePatch> {
        @Override
        public boolean isValid(ProfilePatch patch, ConstraintValidatorContext context) {
            context.disableDefaultConstraintViolation();
            boolean valid = true;
            if (patch.namePresent && (patch.displayName == null || patch.displayName.isBlank())) {
                context.buildConstraintViolationWithTemplate("must not be blank")
                        .addPropertyNode("displayName").addConstraintViolation();
                valid = false;
            }
            if (patch.suburbPresent && patch.defaultSuburb != null && patch.defaultSuburb.isBlank()) {
                context.buildConstraintViolationWithTemplate("must be nonblank or null")
                        .addPropertyNode("defaultSuburb").addConstraintViolation();
                valid = false;
            }
            return valid;
        }
    }
}
