package io.tieringkv.command;

import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespError;
import io.tieringkv.protocol.RespInteger;
import io.tieringkv.protocol.RespSimpleString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** SCRIPT 命令族（ADR-0340 + ADR-0404 权衡 3 选项 1）：无 Lua 运行时下 LOAD/EVAL/EVALSHA 统一诚实 Fail-Fast。 */
class ScriptCommandFamilyTest {

    private TestCommandRunner runner() {
        return new TestCommandRunner(MemTable.create());
    }

    @Test
    void scriptLoadFailsFastAndExistsReturnsZeros() {
        TestCommandRunner runner = runner();
        RespValue load = runner.exec("script", "load", "return 1");
        assertThat(load).isInstanceOf(RespError.class);
        assertThat(((RespError) load).message())
                .contains("scripting engine not available");
        RespArray missing = (RespArray) runner.exec(
                "script", "exists", "0".repeat(40), "a".repeat(40));
        assertThat(missing.values()).hasSize(2);
        assertThat(((RespInteger) missing.values().get(0)).value()).isZero();
        assertThat(((RespInteger) missing.values().get(1)).value()).isZero();
    }

    @Test
    void scriptFlushReturnsOk() {
        TestCommandRunner runner = runner();
        assertThat(runner.exec("script", "flush"))
                .isEqualTo(new RespSimpleString("OK"));
    }

    @Test
    void evalExplicitlyUnavailable() {
        TestCommandRunner runner = runner();
        RespValue eval = runner.exec("eval", "return 1", "0");
        assertThat(eval).isInstanceOf(RespError.class);
        assertThat(((RespError) eval).message())
                .contains("scripting engine not available");
        RespValue evalsha = runner.exec("evalsha", "0".repeat(40), "0");
        assertThat(evalsha).isInstanceOf(RespError.class);
        assertThat(((RespError) evalsha).message())
                .contains("scripting engine not available");
    }

    @Test
    void unknownSubcommandAndArityRejected() {
        TestCommandRunner runner = runner();
        assertThat(runner.exec("script"))
                .isInstanceOf(RespError.class);
        assertThat(runner.exec("script", "bogus"))
                .isInstanceOf(RespError.class);
        assertThat(runner.exec("script", "load"))
                .isInstanceOf(RespError.class);
    }
}
