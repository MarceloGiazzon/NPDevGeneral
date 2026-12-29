package com.finalexec.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

class MySqlReadCommittedEnvironmentPostProcessorTest {

    private static final String PROPERTY = MySqlReadCommittedEnvironmentPostProcessor.PROPERTY;

    private static MockEnvironment processed(MockEnvironment environment) {
        new MySqlReadCommittedEnvironmentPostProcessor()
                .postProcessEnvironment(environment, new SpringApplication());
        return environment;
    }

    @Test
    void mySqlAndMariaDbRunAtReadCommitted() {
        for (String url : new String[] {"jdbc:mysql://db:3306/app", "jdbc:mariadb://db:3306/app"}) {
            MockEnvironment environment = processed(new MockEnvironment().withProperty("spring.datasource.url", url));
            assertEquals("TRANSACTION_READ_COMMITTED", environment.getProperty(PROPERTY), url);
        }
    }

    @Test
    void theOtherEnginesKeepTheirOwnDefault() {
        MockEnvironment environment = processed(
                new MockEnvironment().withProperty("spring.datasource.url", "jdbc:postgresql://db:5432/app"));
        assertNull(environment.getProperty(PROPERTY));
    }

    @Test
    void anOperatorsOwnSettingWins() {
        MockEnvironment environment = processed(new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:mysql://db:3306/app")
                .withProperty(PROPERTY, "TRANSACTION_REPEATABLE_READ"));
        assertEquals("TRANSACTION_REPEATABLE_READ", environment.getProperty(PROPERTY));
    }
}
