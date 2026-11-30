package com.commerceos.shared.tenancy;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declarative boundary guaranteeing an active Spring transaction bound to PostgreSQL
 * {@code app.tenant_id} via {@code set_config('app.tenant_id', :tenantId, true)}.
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Inherited
public @interface RequiresTenantTransaction {

    boolean readOnly() default false;
}
