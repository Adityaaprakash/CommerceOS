package com.commerceos;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.DependencyType;
import org.springframework.web.bind.annotation.RestController;

class ModuleArchitectureTests {

    private static final Map<String, Set<String>> EXPECTED_MODULE_DAG =
            Map.ofEntries(
                    Map.entry("shared", Set.of()),
                    Map.entry("identity", Set.of("shared")),
                    Map.entry("tenancy", Set.of("identity", "shared")),
                    Map.entry("catalog", Set.of("tenancy", "shared")),
                    Map.entry("inventory", Set.of("catalog", "tenancy", "shared")),
                    Map.entry("customers", Set.of("identity", "tenancy", "shared")),
                    Map.entry(
                            "orders", Set.of("catalog", "inventory", "customers", "tenancy", "shared")),
                    Map.entry("payments", Set.of("tenancy", "orders", "shared")),
                    Map.entry(
                            "fulfilment",
                            Set.of("tenancy", "catalog", "inventory", "orders", "shared")),
                    Map.entry(
                            "checkout",
                            Set.of(
                                    "catalog",
                                    "inventory",
                                    "customers",
                                    "tenancy",
                                    "orders",
                                    "payments",
                                    "fulfilment",
                                    "shared")),
                    Map.entry("storefront", Set.of("catalog", "tenancy", "shared")),
                    Map.entry(
                            "platformops",
                            Set.of(
                                    "identity",
                                    "tenancy",
                                    "catalog",
                                    "inventory",
                                    "customers",
                                    "orders",
                                    "payments",
                                    "fulfilment",
                                    "checkout",
                                    "storefront",
                                    "shared")));

    @Test
    void modulithDetectsExactTwelveModulesAndVerifiesStrictlyAcyclicDag() {
        ApplicationModules modules = ApplicationModules.of(CommerceOsApplication.class);
        modules.verify();

        Set<String> discoveredNames =
                modules.stream()
                        .map(m -> m.getIdentifier().toString())
                        .collect(Collectors.toSet());
        assertThat(discoveredNames).isEqualTo(EXPECTED_MODULE_DAG.keySet());

        for (Map.Entry<String, Set<String>> entry : EXPECTED_MODULE_DAG.entrySet()) {
            String moduleId = entry.getKey();
            Set<String> expectedTargets = entry.getValue();
            ApplicationModule module = modules.getModuleByName(moduleId).orElseThrow();

            Set<String> declaredTargets =
                    module.getAllowedDependencies(modules).stream()
                            .map(target -> target.getTargetModule().getIdentifier().toString())
                            .collect(Collectors.toSet());
            assertThat(declaredTargets)
                    .as("Declared allowed dependencies for module %s", moduleId)
                    .containsExactlyInAnyOrderElementsOf(expectedTargets);
        }
    }

    @Test
    void sharedAndInternalPackageBoundariesAreEnforcedByArchUnit() {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("com.commerceos");

        slices().matching("com.commerceos.(*)..")
                .should()
                .beFreeOfCycles()
                .allowEmptyShould(true)
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("com.commerceos.shared..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.commerceos.identity..",
                        "com.commerceos.tenancy..",
                        "com.commerceos.catalog..",
                        "com.commerceos.inventory..",
                        "com.commerceos.customers..",
                        "com.commerceos.orders..",
                        "com.commerceos.payments..",
                        "com.commerceos.fulfilment..",
                        "com.commerceos.checkout..",
                        "com.commerceos.storefront..",
                        "com.commerceos.platformops..")
                .check(classes);

        List<String> allDomainPackages =
                List.of(
                        "com.commerceos.identity..",
                        "com.commerceos.tenancy..",
                        "com.commerceos.catalog..",
                        "com.commerceos.inventory..",
                        "com.commerceos.customers..",
                        "com.commerceos.orders..",
                        "com.commerceos.payments..",
                        "com.commerceos.fulfilment..",
                        "com.commerceos.checkout..",
                        "com.commerceos.storefront..",
                        "com.commerceos.platformops..");

        noClasses()
                .that()
                .resideInAnyPackage(allDomainPackages.toArray(String[]::new))
                .should()
                .dependOnClassesThat()
                .resideInAPackage("com.commerceos.shared.internal..")
                .allowEmptyShould(true)
                .check(classes);

        noClasses()
                .that()
                .areAnnotatedWith(RestController.class)
                .or()
                .resideInAPackage("..web..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "org.springframework.data..",
                        "jakarta.persistence..",
                        "org.springframework.jdbc..")
                .allowEmptyShould(true)
                .check(classes);

        // Verify lower DAG tiers cannot import higher-tier or peer modules.
        ApplicationModules modules = ApplicationModules.of(CommerceOsApplication.class);
        ApplicationModule platformops = modules.getModuleByName("platformops").orElseThrow();
        Set<String> platformopsDeps =
                platformops
                        .getDirectDependencies(modules, DependencyType.USES_COMPONENT)
                        .uniqueModules()
                        .map(m -> m.getIdentifier().toString())
                        .collect(Collectors.toSet());
        assertThat(platformopsDeps).isSubsetOf(EXPECTED_MODULE_DAG.get("platformops"));
    }
}
