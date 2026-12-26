package cn.managame.network.netty;

import java.util.HashSet;
import java.util.Set;

/** Both pipeline sections share one set of names. Public for the HTTP initializer only, not API. */
public final class PipelineHandlers {
    public final HandlerChain.Builder front, application;

    public PipelineHandlers(Set<String> reserved) {
        Set<String> names = new HashSet<>();
        front = new HandlerChain.Builder(reserved, names);
        application = new HandlerChain.Builder(reserved, names);
    }
}
