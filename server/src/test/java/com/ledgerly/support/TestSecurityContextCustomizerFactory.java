package com.ledgerly.support;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.MergedContextConfiguration;

import java.util.List;

/**
 * Supplies ephemeral JWT signing secret and seed passwords to test Spring contexts.
 */
public class TestSecurityContextCustomizerFactory implements ContextCustomizerFactory {

    @Override
    public ContextCustomizer createContextCustomizer(
        Class<?> testClass,
        List<ContextConfigurationAttributes> configAttributes
    ) {
        return new TestSecurityContextCustomizer();
    }

    private static final class TestSecurityContextCustomizer implements ContextCustomizer {

        @Override
        public void customizeContext(
            ConfigurableApplicationContext context,
            MergedContextConfiguration mergedConfig
        ) {
            TestPropertyValues.of(
                "ledgerly.security.jwt.secret=" + TestSecurityCredentials.JWT_SECRET,
                "ledgerly.security.seed.admin-password=" + TestSecurityCredentials.ADMIN_PASSWORD,
                "ledgerly.security.seed.analyst-password=" + TestSecurityCredentials.ANALYST_PASSWORD,
                "ledgerly.security.seed.client-password=" + TestSecurityCredentials.CLIENT_PASSWORD
            ).applyTo(context);
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof TestSecurityContextCustomizer;
        }

        @Override
        public int hashCode() {
            return TestSecurityContextCustomizer.class.hashCode();
        }
    }
}
