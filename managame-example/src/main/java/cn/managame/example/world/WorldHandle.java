package cn.managame.example.world;

import cn.managame.Metadata;
import cn.managame.example.DomainConstant;
import cn.managame.example.proto.World;
import cn.managame.example.rpc.GameRpc;
import cn.managame.example.server.Session;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.dispatch.HandleContext;
import cn.managame.runtime.dispatch.HandleResult;
import java.util.HashMap;
import java.util.Map;

/** 世界服的处理器，和客户端请求的处理器写法一样，经 RPC 调到这里。都在世界的那一条路由上依次执行，所以不用加锁。 */
@Domain(value = DomainConstant.WORLD, routeKey = DomainConstant.WORLD_KEY)
public class WorldHandle {
    /** 世界已满，参数是人数上限。 */
    public static final int WORLD_FULL = 10_001;
    private static final int MAX_ONLINE = 10_000;
    private record Login(int node, long id) {}
    private final Map<Long, Login> online = new HashMap<>();
    private final GameRuntime runtime;

    public WorldHandle(GameRuntime runtime) { this.runtime = runtime; }

    @HandleMethod
    public HandleResult join(HandleContext context, World.JoinWorldReq joinWorldReq) {
        long roleId = joinWorldReq.getRoleId();
        if (online.size() >= MAX_ONLINE && !online.containsKey(roleId))
            return HandleResult.fail(WORLD_FULL, String.valueOf(MAX_ONLINE));
        online.put(roleId, new Login(context.metadata().get(GameRpc.SOURCE_NODE), context.metadata().get(Session.LOGIN_ID)));
        return HandleResult.ok(World.JoinWorldRes.newBuilder().setOnline(online.size()).build());
    }

    /** 旧连接迟到的离线通知不能移除同一角色的新会话。 */
    public void leave(int node, long roleId, Metadata metadata) {
        Login login = new Login(node, metadata.get(Session.LOGIN_ID));
        runtime.handOn(GameContext.of(DomainConstant.WORLD, DomainConstant.WORLD_KEY), _ -> online.remove(roleId, login));
    }

    /** 游戏服断开时清掉仍由它持有的角色。 */
    public void disconnected(int node) {
        runtime.handOn(GameContext.of(DomainConstant.WORLD, DomainConstant.WORLD_KEY), _ -> online.values().removeIf(login -> login.node() == node));
    }
}
