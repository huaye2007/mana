package cn.managame.example.ai;

import cn.managame.FrameworkErrorCodes;
import cn.managame.IdGenerator;
import cn.managame.Metadata;
import cn.managame.ai.AiClient;
import cn.managame.ai.AiCodec;
import cn.managame.ai.annotation.McpTool;
import cn.managame.ai.mcp.McpHttpHandler;
import cn.managame.ai.mcp.McpToolCall;
import cn.managame.ai.mcp.McpToolDefinition;
import cn.managame.ai.mcp.McpToolInterceptor;
import cn.managame.ai.mcp.McpToolResult;
import cn.managame.ai.mcp.McpTools;
import cn.managame.ai.spi.AiDispatcher;
import cn.managame.ai.spi.McpToolExecutor;
import cn.managame.network.http.HttpInitializer;
import cn.managame.network.netty.NetworkServer;
import cn.managame.runtime.Context;
import cn.managame.runtime.Continuation;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameRuntimeException;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.http.HttpResult;
import cn.managame.runtime.time.GameTime;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;

/**
 * 游戏服的 AI 接入装配与全生命周期编排（全服仅暴露唯一一个 {@link AiClient}，启动期一次性桥接 {@link GameRuntime}）：
 * <ul>
 *   <li>出站：{@link AiClient} 通过 {@link AiDispatcher} 自动强制校验并捕获调用方 {@link Context} 与路由 {@link Continuation}，
 *       自动透传 {@code X-Trace-Id}，全服百余业务模块直接调 {@code aiClient.call} / {@code stream} 即可在原路由收回调</li>
 *   <li>入站：{@link McpTools} 通过 {@link McpToolExecutor#prepare} 在启动期校验并记录每个工具的 {@code @Domain}，
 *       运行期按工具参数或固定键投递到玩家路由，异步回调经 {@code complete} 回到路由</li>
 *   <li>启停顺序：{@link McpEndpoint} 实现最高阶段 {@link SmartLifecycle}，保证开服就绪后再监听 {@code /mcp}，
 *       停服时最先关 {@code /mcp} 入口 → 再关客户端网关/RPC → 再关 {@code AiClient}/{@code McpTools}（在途回调安全回到
 *       仍存活的 {@code GameRuntime}）→ 最后关 {@code GameRuntime} 与 {@code GameData}（刷盘实体与审计日志）</li>
 * </ul>
 */
@Configuration
public class AiConfig {

    @Bean
    public AiCodec aiCodec() {
        ObjectMapper mapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return new AiCodec() {
            @Override public String encode(Object value) throws Exception { return mapper.writeValueAsString(value); }
            @Override public byte[] encodeBytes(Object value) throws Exception { return mapper.writeValueAsBytes(value); }
            @Override public Object decode(String json, Type type) throws Exception {
                return mapper.readValue(json, mapper.constructType(type));
            }
            @Override public Object decodeBytes(byte[] utf8, Type type) throws Exception {
                return mapper.readValue(utf8, mapper.constructType(type));
            }
        };
    }

    @Bean
    @DependsOn("gameRuntime")
    public AiClient aiClient(GameRuntime runtime, AiCodec aiCodec, Environment env) {
        String baseUrl = env.getProperty("ai.service.url", "http://127.0.0.1:8081/api/ai");
        String token = env.getProperty("ai.service.token", "dev-ai-token");
        int serverId = env.getProperty("rpc.node", Integer.class, 2);

        AiDispatcher runtimeDispatcher = new AiDispatcher() {
            @Override public Executor capture(Object explicitContext) {
                if (explicitContext != null) {
                    Context target = (Context) explicitContext;
                    runtime.checkRoute(target.domain(), target.routeKey());
                    return task -> runtime.handOn(target, _ -> task.run());
                }
                Continuation back = runtime.continuation();
                return task -> back.execute(_ -> task.run());
            }

            @Override public Metadata metadata(Object explicitContext) {
                if (explicitContext instanceof Context target) return target.metadata();
                return Context.hasCurrent() ? Context.current().metadata() : Metadata.empty();
            }
        };

        return AiClient.builder(baseUrl)
                .codec(aiCodec)
                .dispatcher(runtimeDispatcher)
                .timeout(Duration.ofSeconds(10))
                .streamIdleTimeout(Duration.ofSeconds(5))
                .header("Authorization", () -> "Bearer " + token)
                .header("X-Game-Server-Id", String.valueOf(serverId))
                .propagate(NpcAiService.TRACE_ID, "X-Trace-Id")
                .build();
    }

    @Bean
    @DependsOn("gameRuntime")
    public McpTools mcpTools(GameRuntime runtime, AiCodec aiCodec, PlayerBagService bagService,
            AiAuditLogRepository auditLogRepo, IdGenerator ids) {
        // 1. 启动时校验工具的执行域和取键规则，调用时投递到 GameRuntime
        McpToolExecutor runtimeExecutor = runtimeToolExecutor(runtime);

        // 2. 角色权限 + 跨玩家防越权：NPC 只能调 npc 组只读工具，且编译路由键必须等于绑定头 X-Role-Id
        McpToolInterceptor playerScopeGuard = new McpToolInterceptor() {
            @Override public boolean allowList(Map<String, String> headers, McpToolDefinition tool) {
                return !"npc".equals(headers.get("X-Caller")) || ("npc".equals(tool.group()) && tool.readOnly());
            }

            @Override public boolean before(McpToolCall call) {
                if ("npc".equals(call.context().header("X-Caller"))) {
                    if (!"npc".equals(call.definition().group()) || !call.definition().readOnly()) return false;
                    String boundRoleId = call.context().header("X-Role-Id");
                    if (boundRoleId == null || !call.hasRouteKey()
                            || !boundRoleId.equals(String.valueOf(call.routeKey()))) {
                        call.context().fail(FrameworkErrorCodes.AI_TOOL_REJECTED,
                                "Cross-player access denied: bound role " + boundRoleId
                                        + ", requested " + (call.hasRouteKey() ? call.routeKey() : "none"));
                        return false;
                    }
                }
                return true;
            }
        };

        // 3. 写工具全量审计：无论成功或失败，均异步写入真实原始 JSON 参数到 ai_audit_log 表留痕
        McpToolInterceptor writeAuditInterceptor = new McpToolInterceptor() {
            @Override public void after(McpToolCall call, McpToolResult result) {
                if (call.definition().readOnly()) return;
                String caller = call.context().header("X-Caller");
                String traceId = call.context().header("X-Trace-Id");
                long roleId = call.hasRouteKey() ? call.routeKey() : 0L;
                auditLogRepo.insert(new AiAuditLog(
                        ids.generateId(),
                        "MCP_WRITE",
                        caller != null ? caller : "unknown",
                        roleId,
                        call.toolName(),
                        traceId != null ? traceId : "",
                        call.rawArgumentsJson(),
                        result.code(),
                        0,
                        GameTime.currentTimeMillis()));
            }
        };

        return McpTools.builder()
                .codec(aiCodec)
                .executor(runtimeExecutor)
                .intercept(List.of(playerScopeGuard, writeAuditInterceptor))
                .timeout(Duration.ofSeconds(10))
                .resultAdapter(res -> res instanceof HttpResult r
                        ? (r.code() == 0 ? McpToolResult.ok(r.data()) : McpToolResult.fail(r.code(), r.msg()))
                        : null)
                .register(List.of(bagService))
                .build();
    }

    /** 启动时校验并记录每个工具的执行域，调用和回调使用同一路由。 */
    public static McpToolExecutor runtimeToolExecutor(GameRuntime runtime) {
        record ToolRoute(int domain, long fixedKey) {
            long key(McpToolCall call) { return call.hasRouteKey() ? call.routeKey() : fixedKey; }
        }
        Map<String, ToolRoute> routes = new HashMap<>();
        return new McpToolExecutor() {
            @Override public void prepare(McpToolDefinition definition, Method method) {
                if (method == null) return;
                Domain domain = method.getAnnotation(Domain.class);
                if (domain == null) domain = method.getDeclaringClass().getAnnotation(Domain.class);
                if (domain == null) return;
                if (method.getAnnotation(McpTool.class).routeKey().isEmpty())
                    runtime.checkRoute(domain.value(), domain.routeKey());
                else runtime.checkDomain(domain.value());
                routes.put(definition.name(), new ToolRoute(domain.value(), domain.routeKey()));
            }

            @Override public void execute(McpToolCall call, Runnable task) {
                ToolRoute route = routes.get(call.toolName());
                if (route == null) {
                    McpToolExecutor.virtualThreads().execute(call, task);
                    return;
                }
                long routeKey = route.key(call);
                if (routeKey == 0) {
                    call.context().fail(FrameworkErrorCodes.AI_TOOL_INVALID_ARGS, "A nonzero routeKey is required");
                    return;
                }
                try {
                    runtime.execute(GameContext.of(route.domain(), routeKey), new GameTask<Context>() {
                        @Override public void run(Context context) { task.run(); }

                        @Override public void refused(Context context) {
                            call.context().fail(FrameworkErrorCodes.AI_TOOL_REJECTED,
                                    "MCP tool refused on route (" + route.domain() + ":" + routeKey + ")");
                        }
                    });
                } catch (GameRuntimeException refused) {
                    call.context().fail(refused.errorCode(), FrameworkErrorCodes.describe(refused.errorCode()));
                }
            }

            @Override public void complete(McpToolCall call, Runnable completion) {
                ToolRoute route = routes.get(call.toolName());
                if (route == null) {
                    McpToolExecutor.virtualThreads().complete(call, completion);
                    return;
                }
                try {
                    runtime.handOn(GameContext.of(route.domain(), route.key(call)), new GameTask<Context>() {
                        @Override public void run(Context context) { completion.run(); }

                        @Override public void refused(Context context) {
                            if (Context.hasCurrent()) completion.run();
                            else McpToolExecutor.virtualThreads().complete(call, completion);
                        }
                    });
                } catch (GameRuntimeException runtimeClosed) {
                    // handOn 在抛出异常前已调用 refused，不能再次完成。
                }
            }
        };
    }

    @Bean
    @DependsOn({"gameServer", "aiClient"})
    public McpEndpoint mcpEndpoint(McpTools mcpTools, Environment env) {
        int port = env.getProperty("ai.mcp.port", Integer.class, 8082);
        String mcpToken = env.getProperty("ai.mcp.token", "dev-mcp-token");
        String gmToken = env.getProperty("ai.mcp.gm-token", "");
        BearerTokenAuthHandler authHandler = new BearerTokenAuthHandler(mcpToken, gmToken);
        return new McpEndpoint(port, mcpTools, authHandler);
    }

    /**
     * 包装 MCP HTTP 监听并绑定 Spring {@link SmartLifecycle}（{@code phase = Integer.MAX_VALUE}）：
     * 启动时在所有游戏仓储、运行时与网关就绪后最后开放 {@code /mcp}；关闭时在任何 Bean 销毁前最先停止接收新 MCP 请求。
     */
    public static final class McpEndpoint implements SmartLifecycle, AutoCloseable {
        private final int configuredPort;
        private final McpTools mcpTools;
        private final BearerTokenAuthHandler authHandler;
        private volatile NetworkServer server;

        McpEndpoint(int configuredPort, McpTools mcpTools, BearerTokenAuthHandler authHandler) {
            this.configuredPort = configuredPort;
            this.mcpTools = mcpTools;
            this.authHandler = authHandler;
        }

        @Override public synchronized void start() {
            if (server != null) return;
            server = NetworkServer.start(new InetSocketAddress("127.0.0.1", configuredPort),
                    HttpInitializer.http()
                            .contextPath("/mcp")
                            .addLast("mcp-auth", authHandler)
                            .handler(McpHttpHandler.builder(mcpTools)
                                    .serverInfo("managame-example", "1.0.0")
                                    .instructions("Game server MCP tools for NPC queries and GM operations")
                                    .build())
                            .build());
        }

        @Override public synchronized void stop() {
            NetworkServer s = server;
            if (s != null) {
                server = null;
                s.close();
            }
        }

        @Override public boolean isRunning() { return server != null; }

        @Override public int getPhase() { return Integer.MAX_VALUE; }

        public int port() {
            NetworkServer s = server;
            if (s == null) throw new IllegalStateException("McpEndpoint is not running");
            return s.port();
        }

        public BearerTokenAuthHandler authHandler() { return authHandler; }

        @Override public void close() { stop(); }
    }
}
