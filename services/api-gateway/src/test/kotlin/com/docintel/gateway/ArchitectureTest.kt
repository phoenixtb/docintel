package com.docintel.gateway

import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.junit.AnalyzeClasses
import com.tngtech.archunit.junit.ArchTest
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.library.GeneralCodingRules

/**
 * The dependency rules of this service, checked on its compiled classes. A rule here is one the
 * code holds today; a direction the code does not hold yet is not asserted (the open ones are
 * listed in docs/dev/MENTAL-MODEL.md, open decisions).
 */
@AnalyzeClasses(packages = ["com.docintel.gateway"], importOptions = [ImportOption.DoNotIncludeTests::class])
class ArchitectureTest {

    @ArchTest
    @JvmField
    val `nothing depends on a controller`: ArchRule = noClasses().that().resideOutsideOfPackage("..gateway.controller..")
        .should().dependOnClassesThat().resideInAPackage("..gateway.controller..")

    /** The gateway keeps no data of its own: no JPA, no JDBC. */
    @ArchTest
    @JvmField
    val `the gateway has no database access`: ArchRule = noClasses()
        .should().dependOnClassesThat().resideInAnyPackage("jakarta.persistence..", "java.sql..", "org.springframework.jdbc..")

    /** Log lines go through SLF4J and the JSON format; nothing writes to the console itself. */
    @ArchTest
    @JvmField
    val `nothing writes to standard output or error`: ArchRule = GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS

    @ArchTest
    @JvmField
    val `nothing logs through java util logging`: ArchRule = GeneralCodingRules.NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING

    /** Collaborators arrive through the constructor, so a class can be built in a plain test. */
    @ArchTest
    @JvmField
    val `nothing is injected into a field`: ArchRule = GeneralCodingRules.NO_CLASSES_SHOULD_USE_FIELD_INJECTION
}
