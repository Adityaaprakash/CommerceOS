package com.commerceos;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

class FailClosedStartupTest {

    @Test
    void defaultProfileFailsClosedWhenDatasourceCredentialsAreAbsent() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(CommerceOsApplication.class)
                        .web(WebApplicationType.NONE)
                        .properties(
                                "COMMERCEOS_DB_URL=",
                                "COMMERCEOS_DB_USERNAME=",
                                "COMMERCEOS_DB_PASSWORD=")
                        .run())
                .isInstanceOf(Exception.class);
    }
}
