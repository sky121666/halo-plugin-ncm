package cn.sky.music;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 架构依赖方向硬约束（测试期守卫）：
 * <ul>
 *   <li>{@code spi} 零依赖内部实现包；</li>
 *   <li>{@code core} 禁止依赖 {@code provider} / {@code app} / {@code legacy}；</li>
 *   <li>{@code provider.<x>} 仅依赖 {@code spi}，禁止依赖 {@code core}/{@code app}/{@code legacy} 且禁止互相依赖；</li>
 *   <li>{@code legacy} 严禁被 {@code spi}/{@code core}/{@code provider} 反向引用。</li>
 * </ul>
 */
class ArchitectureBoundaryTest {

    private static JavaClasses productionClasses;

    @BeforeAll
    static void importClasses() {
        productionClasses = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("cn.sky.music");
    }

    @Test
    void spiHasNoInternalDependencies() {
        noClasses()
            .that().resideInAPackage("cn.sky.music.spi..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "cn.sky.music.core..",
                "cn.sky.music.provider..",
                "cn.sky.music.app..",
                "cn.sky.music.legacy..")
            .check(productionClasses);
    }

    @Test
    void coreDependsOnlyOnSpi() {
        noClasses()
            .that().resideInAPackage("cn.sky.music.core..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "cn.sky.music.provider..",
                "cn.sky.music.app..",
                "cn.sky.music.legacy..")
            .check(productionClasses);
    }

    @Test
    void providersDependOnlyOnSpi() {
        noClasses()
            .that().resideInAPackage("cn.sky.music.provider..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "cn.sky.music.core..",
                "cn.sky.music.app..",
                "cn.sky.music.legacy..")
            .allowEmptyShould(true)
            .check(productionClasses);
    }

    @Test
    void providersDoNotDependOnEachOther() {
        slices()
            .matching("cn.sky.music.provider.(*)..")
            .should().notDependOnEachOther()
            .allowEmptyShould(true)
            .check(productionClasses);
    }

    @Test
    void legacyIsNeverReferencedByCoreOrProviders() {
        noClasses()
            .that().resideInAnyPackage(
                "cn.sky.music.spi..",
                "cn.sky.music.core..",
                "cn.sky.music.provider..")
            .should().dependOnClassesThat().resideInAPackage("cn.sky.music.legacy..")
            .check(productionClasses);
    }
}
