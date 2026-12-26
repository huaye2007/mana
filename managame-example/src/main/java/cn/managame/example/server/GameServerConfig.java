package cn.managame.example.server;

import cn.managame.IdGenerator;
import cn.managame.IdLayout;
import cn.managame.SnowflakeIdGenerator;
import cn.managame.example.DomainConstant;
import cn.managame.example.GamePacketCodec;
import cn.managame.example.NodeConstant;
import cn.managame.example.Protocols;
import cn.managame.example.ai.NpcAiService;
import cn.managame.network.connection.WriteStatus;
import cn.managame.network.netty.ConnectionInitializer;
import cn.managame.network.netty.NetworkHandlers;
import cn.managame.network.netty.NetworkServer;
import cn.managame.rpc.RpcNode;
import cn.managame.rpc.RpcNotify;
import cn.managame.rpc.RpcPeer;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameRuntimeException;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.executor.RouteExecutors;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelOption;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.function.Consumer;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;

/**
 * 游戏服的装配：GameRuntime（只注册 PLAYER 和 LOGIN 域）、Dispatcher，以及客户端 TCP 网关。
 * Spring 按依赖的反序关闭：先停 MCP 与客户端网关、RPC、AiClient/McpTools，再关 GameRuntime 等已接受任务执行完，最后关 GameData 落盘。
 */
@Configuration
public class GameServerConfig {
    private static final System.Logger LOG = System.getLogger(GameServerConfig.class.getName());

    /** 同一游戏服的角色和审计日志共用序列。 */
    @Bean
    public IdGenerator gameIds(Environment env) {
        return new SnowflakeIdGenerator(IdLayout.DEFAULT, env.getProperty("rpc.node", Integer.class, 2));
    }

    @Bean
    public Protocols protocols() { return Protocols.game(); }

    /** 依赖 gameData：GameRuntime 先关，业务任务执行完之后 GameData 才关。 */
    @Bean
    @DependsOn("gameData")
    public GameRuntime gameRuntime() {
        return GameRuntime.builder()
                .domain(DomainConstant.PLAYER, RouteExecutors.virtualThreads())
                .businessIdDomains(List.of(DomainConstant.PLAYER))
                .domain(DomainConstant.LOGIN, RouteExecutors.virtualThreads())   // 登录与账号查询按 userId 路由
                .build();
    }

    /** 注册当前进程里所有标了 @Domain 的 bean 中的 @HandleMethod。 */
    @Bean
    public Dispatcher dispatcher(GameRuntime gameRuntime, ApplicationContext context) {
        return Dispatcher.builder(gameRuntime).register(context.getBeansWithAnnotation(Domain.class).values()).build();
    }

    @Bean
    public NetworkServer gameServer(Dispatcher dispatcher, Protocols protocols,
            GameRuntime gameRuntime, NpcAiService npcAiService, RpcNode rpcNode, Environment env) {
        int port = env.getProperty("game.port", Integer.class, 7001);
        Consumer<Session> onRoleDisconnect = session -> {
            long roleId = session.roleId();
            try {
                gameRuntime.handOn(new GameContext(DomainConstant.PLAYER, roleId, Session.ROLE, roleId, session.metadata()), ctx -> {
                    RpcPeer world = rpcNode.peer(NodeConstant.WORLD);
                    if (world != null && world.notify(RpcNotify.of(Protocols.LEAVE_WORLD, roleId, Session.ROLE,
                            roleId, ctx.metadata(), Unpooled.EMPTY_BUFFER)) == WriteStatus.NOT_WRITABLE)
                        LOG.log(System.Logger.Level.WARNING, "世界服繁忙，未发出角色离线通知 " + roleId);
                    npcAiService.onPlayerDisconnect(roleId);
                });
            } catch (GameRuntimeException closed) {
                // 停服关闭期间 runtime 已拒绝时，直接取消该角色在途 AI 请求避免泄漏
                npcAiService.onPlayerDisconnect(roleId);
            }
        };
        ConnectionInitializer gateway = ConnectionInitializer.tcp()
                .addLast(NetworkHandlers.lengthFieldFraming(GamePacketCodec.MAX_FRAME_LENGTH))
                .addLast("game-codec", new GamePacketCodec(protocols))
                .handler(new GameGateway(dispatcher, protocols, onRoleDisconnect))
                .build();
        return NetworkServer.start(new ServerBootstrap().childHandler(gateway)
                .childOption(ChannelOption.MESSAGE_SIZE_ESTIMATOR, GamePacketCodec.SIZES), new InetSocketAddress(port));
    }
}
