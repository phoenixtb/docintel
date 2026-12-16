package com.docintel.document.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class TenantDataSourceConfigTest {

    @ParameterizedTest
    @CsvSource(
        "jdbc:postgresql://db:5432/docint, jdbc:postgresql://db:5432/docint",
        "jdbc:postgresql://db:5432/docint?user=app&password=s3cret, jdbc:postgresql://db:5432/docint",
        // The case that lost its '?': credentials first, another parameter after them.
        "jdbc:postgresql://db:5432/docint?user=app&password=s3cret&sslmode=require, jdbc:postgresql://db:5432/docint?sslmode=require",
        "jdbc:postgresql://db:5432/docint?sslmode=require&user=app&password=s3cret, jdbc:postgresql://db:5432/docint?sslmode=require",
        "jdbc:postgresql://db:5432/docint?user=app&sslmode=require&password=s3cret&loggerLevel=OFF, jdbc:postgresql://db:5432/docint?sslmode=require&loggerLevel=OFF",
        // A parameter that merely ends in a credential's name is kept.
        "jdbc:postgresql://db:5432/docint?options=-c%20x.user=1&password=p, jdbc:postgresql://db:5432/docint?options=-c%20x.user=1",
        "jdbc:postgresql://db:5432/docint?, jdbc:postgresql://db:5432/docint",
    )
    fun `removes user and password from a JDBC URL and keeps every other parameter`(url: String, expected: String) {
        assertEquals(expected, TenantDataSourceConfig.withoutCredentials(url))
    }
}
