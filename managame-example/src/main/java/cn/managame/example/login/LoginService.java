package cn.managame.example.login;

import cn.managame.IdGenerator;
import cn.managame.example.proto.Login;
import cn.managame.runtime.dispatch.HandleResult;
import org.springframework.stereotype.Service;

@Service
public class LoginService {
    private final UserRepository userRepository;
    private final IdGenerator ids;

    public LoginService(UserRepository userRepository, IdGenerator ids) {
        this.userRepository = userRepository;
        this.ids = ids;
    }

    public HandleResult login(Login.LoginReq loginReq) {
        User user = userRepository.getOrCreate(loginReq.getUserId(), User::new);
        Long roleId = user.getRoleIdMap().get(loginReq.getServerId());
        if (roleId == null) {
            roleId = ids.generateId();
            user.getRoleIdMap().put(loginReq.getServerId(), roleId);
            userRepository.update(user);
        }
        Login.LoginRes.Builder builder = Login.LoginRes.newBuilder();
        builder.setRoleId(roleId);
        return HandleResult.ok(builder.build());
    }
}
