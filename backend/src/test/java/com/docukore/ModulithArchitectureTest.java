package com.docukore;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.core.importer.Location;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.NamedInterface;
import org.springframework.modulith.core.Violations;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Executable Spring Modulith architecture verification for Docukore's modular monolith.
 *
 * <p>Verifies module discovery, explicit closed module boundaries, named public interfaces,
 * allowed dependency directions and absence of inter-module cycles. Includes isolated negative
 * fixtures proving that Spring Modulith's verifier rejects forbidden dependencies and cycles.</p>
 */
class ModulithArchitectureTest
{
    private static final Set<String> EXPECTED_MODULES = Set.of(
        "audit",
        "cabinet.access",
        "cabinet.appointment",
        "cabinet.consultation",
        "cabinet.membership",
        "cabinet.patient",
        "cabinet.prescription",
        "identity",
        "identity.registration",
        "infrastructure",
        "platform",
        "tenant"
    );

    @Test
    void verifiesModuleBoundariesAndAcyclicDependencies()
    {
        ApplicationModules.of(DocukoreApplication.class).verify();
    }

    @Test
    void discoversExpectedClosedModulesAndNamedInterfaces()
    {
        ApplicationModules modules = ApplicationModules.of(DocukoreApplication.class);

        Set<String> discovered = modules.stream()
            .map(module -> module.getIdentifier().toString())
            .collect(Collectors.toSet());
        assertEquals(EXPECTED_MODULES, discovered);

        for (ApplicationModule module : modules)
        {
            assertFalse(module.isOpen(),
                () -> "Module " + module.getIdentifier() + " should remain closed");
        }

        assertNamedInterfaces(modules, "infrastructure", Set.of("bootstrap", "configuration", "diagnostics", "web"));
        assertNamedInterfaces(modules, "platform", Set.of("provisioning"));
        assertNamedInterfaces(modules, "cabinet.membership", Set.of("role-lookup"));
        assertNamedInterfaces(modules, "cabinet.patient", Set.of("chart"));

        ApplicationModule patient = modules.getModuleByName("cabinet.patient").orElseThrow();
        assertTrue(patient.contains("com.docukore.cabinet.patient.medical.PatientMedicalInformationService"));
        assertTrue(patient.contains("com.docukore.cabinet.patient.document.PatientDocumentService"));

        ApplicationModule infrastructure = modules.getModuleByName("infrastructure").orElseThrow();
        assertTrue(infrastructure.contains("com.docukore.infrastructure.web.ApiErrorResponses"));
        assertTrue(infrastructure.contains("com.docukore.infrastructure.diagnostics.RequestDiagnosticsFilter"));
        assertTrue(infrastructure.contains("com.docukore.infrastructure.diagnostics.DeveloperFailureDetails"));
    }

    @Test
    void keepsRootPackageReservedForApplicationEntryPoint()
    {
        JavaClasses productionClasses = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.docukore");

        Set<String> rootTypes = productionClasses.stream()
            .filter(type -> "com.docukore".equals(type.getPackageName()))
            .filter(type -> !"package-info".equals(type.getSimpleName()))
            .map(type -> type.getName())
            .collect(Collectors.toSet());

        assertEquals(Set.of(DocukoreApplication.class.getName()), rootTypes);

        Set<String> rootImporters = productionClasses.stream()
            .filter(type -> !"com.docukore".equals(type.getPackageName()))
            .flatMap(type -> type.getDirectDependenciesFromSelf().stream())
            .filter(dependency -> "com.docukore".equals(dependency.getTargetClass().getPackageName()))
            .map(dependency -> dependency.getOriginClass().getName() + " -> " + dependency.getTargetClass().getName())
            .collect(Collectors.toSet());

        assertEquals(Set.of(), rootImporters);
    }

    @Test
    void rejectsForbiddenDependencyAndCycleInIsolatedFixture()
    {
        ApplicationModules fixtureModules = ApplicationModules.of(
            com.docukore.modulithfixture.FixtureApplication.class,
            (Location ignored) -> true);

        Violations error = assertThrows(Violations.class, fixtureModules::verify);
        String message = error.getMessage();
        assertTrue(message.contains("Cycle detected") && message.contains("depends on"),
            () -> "Expected both cycle and disallowed dependency violations, got: " + message);
        assertTrue(message.contains("beta") && message.contains("alpha"),
            () -> "Expected fixture module names in violation report, got: " + message);
    }

    private static void assertNamedInterfaces(ApplicationModules modules, String moduleName, Set<String> expected)
    {
        ApplicationModule module = modules.getModuleByName(moduleName).orElseThrow();
        Set<String> actual = module.getNamedInterfaces().stream()
            .filter(NamedInterface::isNamed)
            .map(NamedInterface::getName)
            .collect(Collectors.toSet());
        assertEquals(expected, actual, () -> "Unexpected named interfaces on module " + moduleName);
    }
}
