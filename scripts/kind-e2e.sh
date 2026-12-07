#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# Kubernetes 集群内验证（ADR-0102）：kind 拉起 → 应用清单 → 演练 → cleanup。
# 用法：TIERINGKV_KIND_CLUSTER=true scripts/kind-e2e.sh run

CLUSTER=${TIERINGKV_KIND_CLUSTER_NAME:-tiering-kv}
IMAGE=${TIERINGKV_IMAGE:-ghcr.io/holylaw7/tiering-kv:v6.7.0}

case "${1:-run}" in
  run)
    # workflow 的 helm/kind-action 通常已预建同名校集群；
    # 独立运行脚本时才创建，避免与预建集群冲突。
    if ! kind get clusters | grep -qx "$CLUSTER"; then
      kind create cluster --name "$CLUSTER"
    fi
    kind load docker-image "$IMAGE" \
      --name "$CLUSTER"
    kubectl create namespace tiering-kv || true
    if ! kubectl -n tiering-kv get secret tiering-kv-secrets >/dev/null 2>&1; then
      kubectl -n tiering-kv create secret generic tiering-kv-secrets \
        --from-literal=admin-password=ci \
        --from-literal=cluster-auth-token=ci \
        --from-literal=backup-encryption-key=ci
    fi
    kubectl -n tiering-kv apply -f deploy/kubernetes/tiering-kv/
    kubectl -n tiering-kv rollout status statefulset/tiering-kv-meta \
      --timeout=180s
    kubectl -n tiering-kv rollout status statefulset/tiering-kv-storage \
      --timeout=180s
    kubectl -n tiering-kv rollout status deployment/tiering-kv-gateway \
      --timeout=120s
    mkdir -p target
    touch target/kind-cluster-ready
    # 冒烟：gateway Service 端口转发 + RESP SET/GET 响应校验（异常/信号退出自动清理 port-forward）
    PF_PID=""
    cleanup_pf() {
      if [[ -n "${PF_PID}" ]]; then
        kill "${PF_PID}" 2>/dev/null || true
        wait "${PF_PID}" 2>/dev/null || true
        PF_PID=""
      fi
    }
    trap cleanup_pf EXIT INT TERM
    kubectl -n tiering-kv port-forward svc/tiering-kv-gateway 6379:6379 &
    PF_PID=$!
    sleep 3
    resp_smoke="$(timeout 10 bash -c '
      exec 3<>/dev/tcp/127.0.0.1/6379
      printf "*3\r\n\$3\r\nSET\r\n\$2\r\nk1\r\n\$2\r\nv1\r\n" >&3
      IFS= read -r -t 5 set_reply <&3
      printf "*2\r\n\$3\r\nGET\r\n\$2\r\nk1\r\n" >&3
      IFS= read -r -t 5 get_len <&3
      IFS= read -r -t 5 get_val <&3
      exec 3>&-
      printf "%s|%s\n" "${set_reply%$'\''\r'\''}" "${get_val%$'\''\r'\''}"
    ')"
    if [[ "${resp_smoke}" != "+OK|v1" ]]; then
      echo "ERROR: kind gateway RESP smoke unexpected reply: ${resp_smoke}" >&2
      exit 1
    fi
    cleanup_pf
    trap - EXIT INT TERM
    touch target/kind-gateway-smoke
    ;;
  pdb-drain)
    NODE="$(kubectl get nodes -o name | head -1)"
    # 单节点 kind：PDB(minAvailable=2) 会阻塞 drain（驱逐 1 个 pod 后剩余不足 2），
    # 演练前显式解除 PDB；drain 后 uncordon 恢复调度，再验证 StatefulSet 恢复。
    kubectl -n tiering-kv delete pdb tiering-kv-meta-pdb \
      tiering-kv-storage-pdb --ignore-not-found
    timeout 90 kubectl drain "$NODE" \
      --ignore-daemonsets --delete-emptydir-data --force || true
    kubectl uncordon "$NODE" 2>/dev/null || true
    kubectl -n tiering-kv rollout status statefulset/tiering-kv-meta \
      --timeout=120s
    ;;
  cleanup)
    kind delete cluster --name "$CLUSTER"
    rm -f target/kind-cluster-ready target/kind-gateway-smoke
    ;;
  *)
    echo "unknown command: ${1}" >&2
    exit 1
    ;;
esac
