package com.docintel.document

import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.junit.AnalyzeClasses
import com.tngtech.archunit.junit.ArchTest
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.library.GeneralCodingRules

/**
 * The dependency rules of this service, checked on its compiled classes. A rule here is one the
 * code holds today; a direction the code does not hold yet is not asserted (the open ones are
 * listed in docs/dev/MENTAL-MODEL.md, open decisions).
 */
@AnalyzeClasses(packages = ["com.docintel.document"], importOptions = [ImportOption.DoNotIncludeTests::class])
class ArchitectureTest {

    /**
     * The rules of the business can be read and tested with nothing but the language on the
     * classpath: the domain uses itself, the JDK and the Kotlin library, and nothing else.
     * In this service it also names types of `entity` (the status enum lives there): an open
     * decision in docs/dev/MENTAL-MODEL.md, allowed here by name so that nothing else creeps in.
     */
    @ArchTest
    @JvmField
    val `the domain depends only on itself and the language`: ArchRule = classes().that().resideInAPackage("..document.domain..")
        .should().onlyDependOnClassesThat().resideInAnyPackage("..document.domain..", "..document.entity..", "java..", "kotlin..", "org.jetbrains.annotations..")

    /** A controller asks a service; tenant scoping and transactions live below it. */
    @ArchTest
    @JvmField
    val `controllers do not use repositories`: ArchRule = noClasses().that().resideInAPackage("..document.controller..")
        .should().dependOnClassesThat().resideInAPackage("..document.repository..")

    @ArchTest
    @JvmField
    val `nothing depends on a controller`: ArchRule = noClasses().that().resideOutsideOfPackage("..document.controller..")
        .should().dependOnClassesThat().resideInAPackage("..document.controller..")

    /** Who calls a repository is not the repository's business. */
    @ArchTest
    @JvmField
    val `repositories do not use services, controllers, jobs, consumers or filters`: ArchRule =
        noClasses().that().resideInAPackage("..document.repository..")
            .should().dependOnClassesThat().resideInAnyPackage("..document.controller..", "..document.service..", "..document.scheduler..", "..document.messaging..", "..document.filter..")

    /** A service is called from a controller, a consumer or a job alike: it knows no HTTP entry point. */
    @ArchTest
    @JvmField
    val `services do not depend on controllers or filters`: ArchRule = noClasses().that().resideInAPackage("..document.service..")
        .should().dependOnClassesThat().resideInAnyPackage("..document.controller..", "..document.filter..")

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
