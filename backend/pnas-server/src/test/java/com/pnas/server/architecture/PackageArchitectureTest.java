package com.pnas.server.architecture;

import com.pnas.server.PnasServerApplication;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.equivalentTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackages;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleNameEndingWith;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 包边界约束(架构 v0.3 §4)。
 *
 * 注意:包模式必须用**项目内全限定前缀**(com.pnas.server.xxx..),
 * 否则像 `..web..` 会连 `org.springframework.web.*` 一起命中(Ruling R14)。
 */
@AnalyzeClasses(packagesOf = PnasServerApplication.class, importOptions = ImportOption.DoNotIncludeTests.class)
class PackageArchitectureTest {

    private static final String WEB = "com.pnas.server.web..";

    @ArchTest
    static final ArchRule controllers_only_in_allowed_packages = classes()
        .that().haveSimpleNameEndingWith("Controller")
        .should().resideInAnyPackage(
            "com.pnas.server.web..", "com.pnas.server.auth..", "com.pnas.server.iam..",
            "com.pnas.server.files..", "com.pnas.server.job..", "com.pnas.server.media..",
            "com.pnas.server.backup..", "com.pnas.server.audit..", "com.pnas.server.notify..", "com.pnas.server.stream..");

    @ArchTest
    static final ArchRule web_does_not_depend_on_blobstore = noClasses()
        .that().resideInAPackage(WEB)
        .should().dependOnClassesThat().resideInAPackage("com.pnas.server.blobstore..");

    @ArchTest
    static final ArchRule domain_packages_do_not_depend_on_web = noClasses()
        .that().resideInAnyPackage(
            "com.pnas.server.files..", "com.pnas.server.blobstore..", "com.pnas.server.job..",
            "com.pnas.server.iam..", "com.pnas.server.common..", "com.pnas.server.auth..",
            "com.pnas.server.media..", "com.pnas.server.backup..",
            "com.pnas.server.audit..", "com.pnas.server.notify..", "com.pnas.server.stream..")
        .should().dependOnClassesThat().resideInAPackage(WEB)
        .because("web 是接入层;领域/服务包不得反向依赖(见架构 §4)");

    @ArchTest
    static final ArchRule audit_only_depends_on_common_and_session_principal = noClasses()
        .that().resideInAPackage("com.pnas.server.audit..")
        .should().dependOnClassesThat(
            resideInAPackage("com.pnas.server..")
                .and(resideOutsideOfPackages("com.pnas.server.audit..", "com.pnas.server.common.."))
                .and(not(equivalentTo(SessionPrincipal.class))));

    @ArchTest
    static final ArchRule notify_only_depends_on_common_and_session_principal = noClasses()
        .that().resideInAPackage("com.pnas.server.notify..")
        .should().dependOnClassesThat(
            resideInAPackage("com.pnas.server..")
                .and(resideOutsideOfPackages("com.pnas.server.notify..", "com.pnas.server.common.."))
                .and(not(equivalentTo(SessionPrincipal.class)))
                .and(not(equivalentTo(AuditService.class))));

    @ArchTest
    static final ArchRule storage_and_common_do_not_depend_on_controllers = noClasses()
        .that().resideInAnyPackage("com.pnas.server.blobstore..", "com.pnas.server.common..")
        .should().dependOnClassesThat(
            resideInAPackage("com.pnas.server..").and(simpleNameEndingWith("Controller")))
        .because("存储/通用包不得依赖本项目的 Controller");
}
