package io.tieringkv.cluster.rpc;

/** RPC 消息类型（ADR-0041）：Raft 三类请求与对应响应。 */
public enum RpcMessageType {
    APPEND_ENTRIES(1),
    APPEND_ENTRIES_RESPONSE(2),
    REQUEST_VOTE(3),
    REQUEST_VOTE_RESPONSE(4),
    INSTALL_SNAPSHOT(5),
    INSTALL_SNAPSHOT_RESPONSE(6),
    AUTH(7),
    AUTH_RESPONSE(8),
    ERROR(9),
    TIMEOUT_NOW(10),
    TIMEOUT_NOW_RESPONSE(11),
    TXN_PREWRITE(12),
    TXN_PREWRITE_RESPONSE(13),
    TXN_COMMIT(14),
    TXN_COMMIT_RESPONSE(15),
    TXN_ROLLBACK(16),
    TXN_ROLLBACK_RESPONSE(17),
    TXN_HEARTBEAT(18),
    TXN_HEARTBEAT_RESPONSE(19),
    TXN_METADATA(20),
    TXN_METADATA_RESPONSE(21),
    TXN_CHECK_STATUS(22),
    TXN_CHECK_STATUS_RESPONSE(23),
    TXN_RESOLVE_LOCK(24),
    TXN_RESOLVE_LOCK_RESPONSE(25),
    TXN_GET(26),
    TXN_GET_RESPONSE(27),
    META_PROPOSE(28),
    META_PROPOSE_RESPONSE(29),
    META_STATUS(30),
    META_STATUS_RESPONSE(31),
    PUBSUB(32),
    PUBSUB_RESPONSE(33),
    REPLICATION(34),
    REPLICATION_RESPONSE(35),
    TXN_SCAN(36),
    TXN_SCAN_RESPONSE(37),
    TXN_CHECKPOINT(38),
    TXN_CHECKPOINT_RESPONSE(39),
    TXN_TSO(40),
    TXN_TSO_RESPONSE(41),
    TXN_PITR_FLUSH(42),
    TXN_PITR_FLUSH_RESPONSE(43),
    TXN_COMMIT_1PC(44),
    TXN_COMMIT_1PC_RESPONSE(45),
    TXN_TSO_BATCH(46),
    TXN_TSO_BATCH_RESPONSE(47),
    TXN_METADATA_COMMIT_BATCH(48),
    TXN_METADATA_COMMIT_BATCH_RESPONSE(49),
    TXN_METADATA_QUERY(50),
    TXN_METADATA_QUERY_RESPONSE(51),
    TXN_METADATA_DECIDE_COMMIT(52),
    TXN_METADATA_DECIDE_COMMIT_RESPONSE(53);

    private static final RpcMessageType[] BY_WIRE;

    static {
        int max = 0;
        for (RpcMessageType type : values()) {
            if (type.wireValue > max) {
                max = type.wireValue;
            }
        }
        BY_WIRE = new RpcMessageType[max + 1];
        for (RpcMessageType type : values()) {
            BY_WIRE[type.wireValue] = type;
        }
    }

    private final int wireValue;

    RpcMessageType(int wireValue) {
        this.wireValue = wireValue;
    }

    public int wireValue() {
        return wireValue;
    }

    public static RpcMessageType fromWire(int value) {
        if (value >= 0 && value < BY_WIRE.length) {
            RpcMessageType type = BY_WIRE[value];
            if (type != null) {
                return type;
            }
        }
        throw new IllegalArgumentException("unknown rpc type " + value);
    }

    public boolean idempotent() {
        return this == APPEND_ENTRIES || this == REQUEST_VOTE
                || this == INSTALL_SNAPSHOT || this == TIMEOUT_NOW;
    }

    public boolean txn() {
        return (wireValue >= TXN_PREWRITE.wireValue()
                && wireValue <= TXN_GET_RESPONSE.wireValue())
                || (wireValue >= TXN_SCAN.wireValue()
                && wireValue <= TXN_METADATA_DECIDE_COMMIT_RESPONSE.wireValue());
    }

    public RpcMessageType responseType() {
        return switch (this) {
            case TXN_PREWRITE -> TXN_PREWRITE_RESPONSE;
            case TXN_COMMIT -> TXN_COMMIT_RESPONSE;
            case TXN_ROLLBACK -> TXN_ROLLBACK_RESPONSE;
            case TXN_HEARTBEAT -> TXN_HEARTBEAT_RESPONSE;
            case TXN_METADATA -> TXN_METADATA_RESPONSE;
            case TXN_CHECK_STATUS -> TXN_CHECK_STATUS_RESPONSE;
            case TXN_RESOLVE_LOCK -> TXN_RESOLVE_LOCK_RESPONSE;
            case TXN_GET -> TXN_GET_RESPONSE;
            case TXN_SCAN -> TXN_SCAN_RESPONSE;
            case TXN_CHECKPOINT -> TXN_CHECKPOINT_RESPONSE;
            case TXN_TSO -> TXN_TSO_RESPONSE;
            case TXN_PITR_FLUSH -> TXN_PITR_FLUSH_RESPONSE;
            case TXN_COMMIT_1PC -> TXN_COMMIT_1PC_RESPONSE;
            case TXN_TSO_BATCH -> TXN_TSO_BATCH_RESPONSE;
            case TXN_METADATA_COMMIT_BATCH -> TXN_METADATA_COMMIT_BATCH_RESPONSE;
            case TXN_METADATA_QUERY -> TXN_METADATA_QUERY_RESPONSE;
            case TXN_METADATA_DECIDE_COMMIT -> TXN_METADATA_DECIDE_COMMIT_RESPONSE;
            case META_PROPOSE -> META_PROPOSE_RESPONSE;
            case META_STATUS -> META_STATUS_RESPONSE;
            case PUBSUB -> PUBSUB_RESPONSE;
            case REPLICATION -> REPLICATION_RESPONSE;
            default -> throw new IllegalArgumentException(
                    "no response type for " + this);
        };
    }
}
