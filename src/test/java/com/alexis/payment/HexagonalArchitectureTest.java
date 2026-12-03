package com.alexis.payment;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** The rules of CLAUDE.md, executed: an agent (or a human) breaking them fails the build. */
@AnalyzeClasses(packages = "com.alexis.payment", importOptions = ImportOption.DoNotIncludeTests.class)
class HexagonalArchitectureTest {

    @ArchTest
    static final ArchRule domain_is_framework_agnostic = noClasses()
            .that().resideInAnyPackage("..domain..", "..application..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    // Jackson 3 lives in tools.jackson (com.fasterxml.jackson kept: Jackson 2 annotations, azure-core)
                    "org.springframework..", "jakarta.persistence..", "com.fasterxml.jackson..", "tools.jackson..",
                    "org.hibernate..");

    @ArchTest
    static final ArchRule domain_does_not_depend_on_adapters = noClasses()
            .that().resideInAnyPackage("..domain..", "..application..")
            .should().dependOnClassesThat().resideInAnyPackage("..adapter..", "..config..");

    @ArchTest
    static final ArchRule inbound_adapters_do_not_reach_outbound_adapters = noClasses()
            .that().resideInAPackage("..adapter.in..")
            .should().dependOnClassesThat().resideInAPackage("..adapter.out..");

    /**
     * Authentication is an inbound web concern: the domain, the application and the outbound adapters receive a
     * {@code MerchantId}, never a Spring Security type (the OAuth2 client-credentials JWT validation, docs/adr/0009,
     * stays in the web adapter and its configuration).
     */
    @ArchTest
    static final ArchRule only_the_web_adapter_and_config_use_spring_security = noClasses()
            .that().resideOutsideOfPackages("..adapter.in.web..", "..config..")
            .should().dependOnClassesThat().resideInAPackage("org.springframework.security..");

    /**
     * Same for the OAuth2 resource server (JWT, bearer tokens) and the JOSE library behind it: no domain,
     * application or outbound adapter class parses a token or sees a claim. Redundant with the rule above on purpose
     * (it would still hold if that one were ever narrowed to some Spring Security packages).
     */
    @ArchTest
    static final ArchRule only_the_web_adapter_and_config_use_oauth2_and_jose = noClasses()
            .that().resideOutsideOfPackages("..adapter.in.web..", "..config..")
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework.security.oauth2..",
                    "com.nimbusds..");

    @ArchTest
    static final ArchRule only_psp_adapters_use_the_payload_cipher = noClasses()
            .that().resideOutsideOfPackages("..adapter.out.psp..", "..adapter.out.crypto..", "..config..")
            .should().dependOnClassesThat().haveSimpleName("AesGcmPayloadCipher");

    /**
     * Inside the PSP adapters, only the connectors (anti-corruption layers) decrypt: never a transport, a decorator or
     * the router. A new connector is added here by name, on purpose: decrypting is a reviewed decision.
     */
    @ArchTest
    static final ArchRule only_the_connectors_decrypt_among_psp_adapters = noClasses()
            .that().resideInAPackage("..adapter.out.psp..")
            .and().doNotHaveFullyQualifiedName("com.alexis.payment.adapter.out.psp.sandbox.SandboxPspConnector")
            .and().doNotHaveFullyQualifiedName("com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBPspConnector")
            .should().dependOnClassesThat().haveSimpleName("AesGcmPayloadCipher");

    /** The consumer payload's plaintext shape is only known to the connectors (and the payload itself). */
    @ArchTest
    static final ArchRule only_the_connectors_see_the_plaintext_payload = noClasses()
            .that().doNotHaveFullyQualifiedName("com.alexis.payment.adapter.out.psp.sandbox.SandboxPspConnector")
            .and().doNotHaveFullyQualifiedName("com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBPspConnector")
            .and().doNotHaveFullyQualifiedName("com.alexis.payment.adapter.out.psp.ConsumerPayload")
            .and().doNotHaveFullyQualifiedName("com.alexis.payment.adapter.out.psp.ConsumerPayload$Customer")
            .and().doNotHaveFullyQualifiedName("com.alexis.payment.adapter.out.psp.ConsumerPayload$BillingAddress")
            .should().dependOnClassesThat().haveFullyQualifiedName("com.alexis.payment.adapter.out.psp.ConsumerPayload");

    /**
     * The unscoped payment lookup (no merchant) serves the PSP webhooks only: a consumer use case using it would lose
     * the merchant scope (BOLA). Its implementation lives in the persistence adapter, its wiring in config.
     */
    @ArchTest
    static final ArchRule only_the_webhook_use_case_looks_payments_up_without_merchant = noClasses()
            .that().doNotHaveFullyQualifiedName("com.alexis.payment.application.PspEventService")
            .and().resideOutsideOfPackages("..adapter.out.persistence..", "..config..", "..domain.port.out..")
            .should().dependOnClassesThat()
            .haveFullyQualifiedName("com.alexis.payment.domain.port.out.UnscopedPaymentLookupPort");

    @ArchTest
    static final ArchRule no_floating_point_money = noClasses()
            .that().resideInAPackage("..domain.model..")
            .should().accessClassesThat().haveFullyQualifiedName("java.lang.Double")
            .orShould().accessClassesThat().haveFullyQualifiedName("java.lang.Float");
}
