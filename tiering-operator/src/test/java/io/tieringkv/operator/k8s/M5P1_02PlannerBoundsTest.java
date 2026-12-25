package io.tieringkv.operator.k8s;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.tieringkv.operator.OperatorPlanner;
import io.tieringkv.operator.TieringKVClusterSpec;
import io.tieringkv.operator.TieringKVClusterStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yaml.snakeyaml.Yaml;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M5-P1-02 预检 Red 测试（Tiering-KV v7.3.2 修前基线 d8638ffb）。
 *
 * <p>覆盖无界副本/区域扩张链路：</p>
 * <ol>
 *   <li>CRD 的 {@code spec.storageReplicas} 仅有 minimum:1，缺少 maximum 上界；</li>
 *   <li>CRD 的 {@code spec.regionIds} 是普通 array，缺少 maxItems 上界；</li>
 *   <li>{@link OperatorPlanner} 的 validate() 只校验 replicas &gt;= 1 与 regionIds 非空，
 *       对超大 storageReplicas 仍生成 SCALE_UP 计划而不是拒绝；</li>
 *   <li>{@link K8sActionApplier} 的私有 effectiveRegionIds() 以
 *       {@code while (result.size() < storageReplicas)} 线性合成 rN，storageReplicas 越大
 *       分配越多，存在无界内存/CPU 放大。</li>
 * </ol>
 *
 * <p>测试只使用可控小值（Planner 100_000 仅整数运算且不分配集合；effectiveRegionIds 20_000
 * 仅约几 MB），绝不传入可引起 OOM 的数量级。修复后：CRD 声明上界、Planner 拒绝超限、
 * effectiveRegionIds 显式拒绝无界合成，测试应转为 Green。</p>
 */
@EnableKubernetesMockClient(crud = true)
@Timeout(15)
class M5P1_02PlannerBoundsTest {

    private static final String NAMESPACE = "tiering-kv";
    private static final int OVERSIZED_STORAGE_REPLICAS = 100_000;
    private static final int EFFECTIVE_REGION_PROBE_REPLICAS = 20_000;

    KubernetesClient kubernetesClient;

    @Test
    void crdDeclaresMaximumForStorageReplicas() throws Exception {
        Map<String, Object> specProperties = crdSpecProperties();
        @SuppressWarnings("unchecked")
        Map<String, Object> storageReplicas =
                (Map<String, Object>) specProperties.get("storageReplicas");
        Object maximum = storageReplicas == null ? null : storageReplicas.get("maximum");
        assertSoftly(softly -> {
            softly.assertThat(storageReplicas)
                    .as("deploy/operator/tieringkvcluster-crd.yaml must define spec.storageReplicas schema")
                    .isNotNull();
            softly.assertThat(maximum)
                    .as("CRD spec.storageReplicas must declare a finite 'maximum' upper bound (v7.3.2 only has minimum: 1)")
                    .isInstanceOf(Number.class);
        });
        if (maximum instanceof Number bound) {
            assertSoftly(softly -> softly.assertThat(bound.longValue())
                    .as("CRD spec.storageReplicas.maximum must be a positive upper bound")
                    .isPositive());
        }
    }

    @Test
    void crdDeclaresMaxItemsForRegionIds() throws Exception {
        Map<String, Object> specProperties = crdSpecProperties();
        @SuppressWarnings("unchecked")
        Map<String, Object> regionIds =
                (Map<String, Object>) specProperties.get("regionIds");
        Object maxItems = regionIds == null ? null : regionIds.get("maxItems");
        assertSoftly(softly -> {
            softly.assertThat(regionIds)
                    .as("deploy/operator/tieringkvcluster-crd.yaml must define spec.regionIds schema")
                    .isNotNull();
            softly.assertThat(maxItems)
                    .as("CRD spec.regionIds must declare 'maxItems' so a CR cannot carry an unbounded region list (v7.3.2 has no maxItems)")
                    .isInstanceOf(Number.class);
        });
        if (maxItems instanceof Number bound) {
            assertSoftly(softly -> softly.assertThat(bound.longValue())
                    .as("CRD spec.regionIds.maxItems must be a positive upper bound")
                    .isPositive());
        }
    }

    @Test
    void plannerRejectsOversizedStorageReplicasInsteadOfPlanningScaleUp() {
        OperatorPlanner planner = new OperatorPlanner();
        TieringKVClusterSpec spec = new TieringKVClusterSpec(
                3, OVERSIZED_STORAGE_REPLICAS, List.of("r1", "r2"),
                "tiering-kv:v1", null, 0L);
        TieringKVClusterStatus current = new TieringKVClusterStatus(
                3, 2, 1, 1L, "CREATE:cluster");

        assertThatThrownBy(() -> planner.plan(spec, current, 1L, 1))
                .as("OperatorPlanner must reject oversized storageReplicas=100000 (with only 2 declared regions) instead of emitting an unbounded SCALE_UP plan")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void effectiveRegionIdsRejectsUnboundedSyntheticExpansion() throws Exception {
        K8sActionApplier applier = new K8sActionApplier(kubernetesClient);
        K8sTieringKVCluster cluster = sampleCluster(
                "region-bounds", EFFECTIVE_REGION_PROBE_REPLICAS);
        Method effectiveRegionIds = K8sActionApplier.class.getDeclaredMethod(
                "effectiveRegionIds", K8sTieringKVCluster.class);
        effectiveRegionIds.setAccessible(true);

        Throwable rejection = null;
        Object rawResult = null;
        try {
            rawResult = effectiveRegionIds.invoke(applier, cluster);
        } catch (InvocationTargetException reflectionFailure) {
            rejection = reflectionFailure.getCause();
        }
        String returned = describe(rawResult);
        Throwable thrown = rejection;
        assertSoftly(softly -> {
            softly.assertThat(thrown)
                    .as("effectiveRegionIds(storageReplicas=20000, declared regionIds=[r1, r2]) must reject the unbounded linear expansion instead of allocating 20000 synthetic region ids; returned="
                            + returned)
                    .isNotNull();
            if (thrown != null) {
                softly.assertThat(thrown)
                        .as("effectiveRegionIds must fail with an explicit validation exception (expected IllegalArgumentException)")
                        .isInstanceOf(IllegalArgumentException.class);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> crdSpecProperties() throws Exception {
        Path crd = locateCrd();
        Object loaded;
        try (var reader = Files.newBufferedReader(crd)) {
            loaded = new Yaml().load(reader);
        }
        Map<String, Object> root = (Map<String, Object>) loaded;
        Map<String, Object> spec = (Map<String, Object>) root.get("spec");
        List<Map<String, Object>> versions =
                (List<Map<String, Object>>) spec.get("versions");
        Map<String, Object> v1 = versions.stream()
                .filter(version -> "v1".equals(version.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("CRD v1 version entry not found"));
        Map<String, Object> schema = (Map<String, Object>) v1.get("schema");
        Map<String, Object> openApi =
                (Map<String, Object>) schema.get("openAPIV3Schema");
        Map<String, Object> properties =
                (Map<String, Object>) openApi.get("properties");
        Map<String, Object> specSchema =
                (Map<String, Object>) properties.get("spec");
        return (Map<String, Object>) specSchema.get("properties");
    }

    private static Path locateCrd() {
        List<Path> candidates = List.of(
                Path.of("deploy", "operator", "tieringkvcluster-crd.yaml"),
                Path.of("..", "deploy", "operator", "tieringkvcluster-crd.yaml"),
                Path.of("tiering-operator", "..", "deploy", "operator",
                        "tieringkvcluster-crd.yaml"));
        return candidates.stream()
                .filter(Files::isRegularFile)
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "deploy/operator/tieringkvcluster-crd.yaml not found relative to test working directory"));
    }

    private static String describe(Object rawResult) {
        if (rawResult instanceof List<?> list) {
            return "List(size=" + list.size() + ")";
        }
        return String.valueOf(rawResult);
    }

    private static K8sTieringKVCluster sampleCluster(String name,
                                                     int storageReplicas) {
        K8sTieringKVCluster cluster = new K8sTieringKVCluster();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(NAMESPACE);
        meta.setUid("uid-" + name);
        meta.setGeneration(1L);
        cluster.setMetadata(meta);
        K8sTieringKVClusterSpec spec = new K8sTieringKVClusterSpec();
        spec.setMetadataReplicas(3);
        spec.setStorageReplicas(storageReplicas);
        spec.setRegionIds(List.of("r1", "r2"));
        spec.setImage("tiering-kv:v1");
        cluster.setSpec(spec);
        return cluster;
    }
}
