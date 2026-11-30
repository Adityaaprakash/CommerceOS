package com.commerceos.shared.internal.tenancy;

import com.commerceos.shared.tenancy.RequiresTenantTransaction;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.UUID;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.Pointcut;
import org.springframework.aop.support.ComposablePointcut;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * Registers the {@link RequiresTenantTransaction} AOP interceptor binding active PostgreSQL
 * {@code app.tenant_id} session configuration from {@link TenantContextHolder}.
 */
@Configuration(proxyBeanMethods = false)
@Role(BeanDefinition.ROLE_INFRASTRUCTURE)
public class TenantTransactionInterceptorConfig {

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    DefaultPointcutAdvisor tenantTransactionAdvisor(ObjectProvider<TenantTransactionExecutor> executorProvider) {
        Pointcut classPointcut = new AnnotationMatchingPointcut(RequiresTenantTransaction.class, true);
        Pointcut methodPointcut = new AnnotationMatchingPointcut(null, RequiresTenantTransaction.class, true);
        ComposablePointcut pointcut = new ComposablePointcut(classPointcut).union(methodPointcut);

        TenantTransactionInterceptor interceptor = new TenantTransactionInterceptor(executorProvider);
        DefaultPointcutAdvisor advisor = new DefaultPointcutAdvisor(pointcut, interceptor);
        advisor.setOrder(Ordered.LOWEST_PRECEDENCE);
        return advisor;
    }

    static final class TenantTransactionInterceptor implements MethodInterceptor {

        private final ObjectProvider<TenantTransactionExecutor> executorProvider;

        TenantTransactionInterceptor(ObjectProvider<TenantTransactionExecutor> executorProvider) {
            this.executorProvider = Objects.requireNonNull(executorProvider, "executorProvider must not be null");
        }

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            TenantTransactionExecutor executor = executorProvider.getObject();
            UUID tenantId = TenantContextHolder.requireCurrentTenantId();
            RequiresTenantTransaction ann = resolveAnnotation(invocation);
            boolean readOnly = ann != null && ann.readOnly();
            try {
                if (readOnly) {
                    return executor.executeInTenantReadOnlyTransaction(tenantId, () -> proceedUnchecked(invocation));
                }
                return executor.executeInTenantTransaction(tenantId, () -> proceedUnchecked(invocation));
            } catch (WrappedInvocationThrowable wrapper) {
                throw wrapper.getCause();
            }
        }

        private static RequiresTenantTransaction resolveAnnotation(MethodInvocation invocation) {
            Method method = invocation.getMethod();
            RequiresTenantTransaction methodAnn =
                    AnnotatedElementUtils.findMergedAnnotation(method, RequiresTenantTransaction.class);
            if (methodAnn != null) {
                return methodAnn;
            }
            Object target = invocation.getThis();
            if (target == null) {
                return null;
            }
            return AnnotatedElementUtils.findMergedAnnotation(target.getClass(), RequiresTenantTransaction.class);
        }

        private static Object proceedUnchecked(MethodInvocation invocation) {
            try {
                return invocation.proceed();
            } catch (Throwable ex) {
                if (ex instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (ex instanceof Error err) {
                    throw err;
                }
                throw new WrappedInvocationThrowable(ex);
            }
        }
    }

    private static final class WrappedInvocationThrowable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        WrappedInvocationThrowable(Throwable cause) {
            super(cause);
        }
    }
}
