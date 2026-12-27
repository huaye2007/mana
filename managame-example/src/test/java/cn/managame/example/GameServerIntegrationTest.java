package cn.managame.example;

import static org.junit.jupiter.api.Assertions.*;

import cn.managame.FrameworkErrorCodes;
import cn.managame.IdLayout;
import cn.managame.data.DataException;
import cn.managame.data.GameData;
import cn.managame.example.client.GameClient;
import cn.managame.example.login.LoginService;
import cn.managame.example.login.User;
import cn.managame.example.login.UserRepository;
import cn.managame.example.proto.Login;
import cn.managame.example.proto.World;
import cn.managame.example.world.EnterWorldHandle;
import cn.managame.example.world.WorldServerConfig;
import cn.managame.network.netty.NetworkServer;
import cn.managame.rpc.RpcNode;
import cn.managame.runtime.GameContext;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * 端到端集成测试：在同一 JVM 里以 Spring 分别启动纯净的世界服（WorldServerApp）与游戏服（GameServerApp），
 * 验证客户端登录、MySQL(H2) 仓储落库与跨进程 RPC 进入世界。
 */
class GameServerIntegrationTest {

    @Test void worldRosterUsesOnePlatformWorker() throws Exception {
        try (var runtime = new WorldServerConfig().gameRuntime()) {
            var workers = new ArrayBlockingQueue<Thread>(1);
            runtime.execute(GameContext.of(DomainConstant.WORLD, DomainConstant.WORLD_KEY), _ -> workers.add(Thread.currentThread()));
            Thread worker = workers.poll(5, TimeUnit.SECONDS);
            assertNotNull(worker);
            assertFalse(worker.isVirtual());
            runtime.handOn(GameContext.of(DomainConstant.WORLD, DomainConstant.WORLD_KEY), _ -> workers.add(Thread.currentThread()));
            assertSame(worker, workers.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test void newRolesHaveDistinctServerIdsAndReturningUsersKeepTheirRole() throws Exception {
        try (var world = startWorld();
             var game = startGame(world.getBean(RpcNode.class).port())) {
            LoginService login = game.getBean(LoginService.class);
            var roleIds = new HashSet<Long>();
            for (long userId = 1; userId <= 100; userId++) {
                Login.LoginReq request = Login.LoginReq.newBuilder().setServerId(1).setUserId(userId).build();
                long roleId = ((Login.LoginRes) login.login(request).data()).getRoleId();
                assertEquals(2, IdLayout.DEFAULT.data(roleId));
                assertTrue(roleIds.add(roleId));
                assertEquals(roleId, ((Login.LoginRes) login.login(request).data()).getRoleId());
            }
        }
    }

    @Test void conflictingStoredServerIdsRejectLoginWithoutOverwritingTheRow() throws Exception {
        try (var world = startWorld();
             var game = startGame(world.getBean(RpcNode.class).port());
             var connection = game.getBean(DataSource.class).getConnection();
             var statement = connection.createStatement()) {
            String json = "{\"1\":111,\"01\":222}";
            statement.executeUpdate("INSERT INTO `user` VALUES (1, '" + json + "')");
            var request = Login.LoginReq.newBuilder().setUserId(1).setServerId(3).build();
            var error = assertThrows(DataException.class, () -> game.getBean(LoginService.class).login(request));
            assertEquals(FrameworkErrorCodes.DATA_LOAD_FAILED, error.errorCode());
            game.getBean(GameData.class).flush();
            try (var rows = statement.executeQuery("SELECT role_id_map FROM `user` WHERE user_id = 1")) {
                assertTrue(rows.next());
                assertEquals(json, rows.getString(1));
            }
        }
    }

    @Test void fullGameWorldRpcAndDataFlow() throws Exception {
        try (var world = startWorld();
             var game = startGame(world.getBean(RpcNode.class).port())) {

            long userId = 10001L;
            long roleId;
            try (GameClient client = client(game)) {
                roleId = login(client, userId);
                assertTrue(roleId > 0);
                assertEquals(1, enter(client));
            }

            User saved = game.getBean(UserRepository.class).get(userId);
            assertNotNull(saved);
            assertEquals(roleId, saved.getRoleIdMap().get(1));
        }
    }

    @Test void leavingRejoiningAndLosingAGameServerKeepTheOnlineCountAccurate() throws Exception {
        try (var world = startWorld();
             var game = startGame(world.getBean(RpcNode.class).port());
             var other = startGame(world.getBean(RpcNode.class).port(), 3);
             var observer = client(other);
             var replacement = client(game)) {
            assertEquals(EnterWorldHandle.LOGIN_REQUIRED,
                    observer.request(World.EnterWorldReq.getDefaultInstance()).get(5, TimeUnit.SECONDS).getCode());
            login(observer, 101);
            assertEquals(1, enter(observer));
            try (var old = client(game)) {
                long role = login(old, 102);
                assertEquals(2, enter(old));
                assertEquals(role, login(replacement, 102));
                assertEquals(2, enter(replacement));
            }
            try (var another = client(game)) {
                login(another, 103);
                assertEquals(3, enter(another), "the old session must not remove the new login");
            }
            awaitOnline(observer, 2);
            game.getBean(RpcNode.class).close();
            awaitOnline(observer, 1);
        }
    }

    private static GameClient client(AnnotationConfigApplicationContext game) throws Exception {
        RpcNode rpc = game.getBean(RpcNode.class);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!rpc.peer(NodeConstant.WORLD).isConnected() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(rpc.peer(NodeConstant.WORLD).isConnected());
        return GameClient.connect(new InetSocketAddress("127.0.0.1", game.getBean(NetworkServer.class).port()),
                Protocols.game(), push -> {}, Duration.ofSeconds(5));
    }

    private static long login(GameClient client, long userId) throws Exception {
        GamePacket reply = client.request(Login.LoginReq.newBuilder().setServerId(1).setToken("tok")
                .setUserId(userId).build()).get(5, TimeUnit.SECONDS);
        assertEquals(FrameworkErrorCodes.SUCCESS, reply.getCode());
        return ((Login.LoginRes) reply.getBody()).getRoleId();
    }

    private static int enter(GameClient client) throws Exception {
        GamePacket reply = client.request(World.EnterWorldReq.getDefaultInstance()).get(5, TimeUnit.SECONDS);
        assertEquals(FrameworkErrorCodes.SUCCESS, reply.getCode());
        return ((World.JoinWorldRes) reply.getBody()).getOnline();
    }

    private static void awaitOnline(GameClient observer, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int online;
        while ((online = enter(observer)) != expected && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(expected, online);
    }

    private static AnnotationConfigApplicationContext startWorld() {
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("world-test", Map.of(
                "rpc.node", NodeConstant.WORLD,
                "rpc.port", 0)));
        ctx.register(WorldServerApp.class);
        ctx.refresh();
        return ctx;
    }

    private static AnnotationConfigApplicationContext startGame(int worldRpcPort) throws Exception {
        return startGame(worldRpcPort, 2);
    }

    private static AnnotationConfigApplicationContext startGame(int worldRpcPort, int nodeId) throws Exception {
        String jdbcUrl = "jdbc:h2:mem:example_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("game-test", Map.of(
                "rpc.node", nodeId,
                "rpc.peers", NodeConstant.WORLD + "=127.0.0.1:" + worldRpcPort,
                "game.port", 0,
                "ai.mcp.port", 0,
                "mysql.url", jdbcUrl,
                "mysql.user", "sa",
                "mysql.password", "test")));
        ctx.register(GameServerApp.class);
        ctx.refresh();
        return ctx;
    }
}
