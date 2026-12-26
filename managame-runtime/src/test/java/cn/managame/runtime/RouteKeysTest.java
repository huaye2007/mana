package cn.managame.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.managame.Metadata;
import cn.managame.runtime.annotation.AnnotatedMethod;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.executor.RouteExecutors;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RouteKeysTest {
    private static final int PLAYER = 1, GUILD = 2, ROOM = 3;
    private static final byte ROLE = 1;

    record Donate(long guildId, int amount) {}
    record Chat(String text) {
        int roomId() { return 9; }
    }
    /** As protobuf generates it: a private field with a trailing underscore and a getter. */
    static final class ApplyReq {
        private final long guildId_ = 6;
        public long getGuildId() { return guildId_; }
    }
    static class Base {
        long guildId = 5;
    }
    static class Derived extends Base {}
    interface Keyed<T> { T guildId(); }
    record Boxed(Long guildId) implements Keyed<Long> {} // also has a compiler-generated Object guildId() bridge
    record Named(String guildId) {}
    /** A method of the exact name wins over the getter. */
    static final class Both {
        long guildId() { return 1; }
        long getGuildId() { return 2; }
    }

    private final GameRuntime runtime = GameRuntime.builder()
            .domain(PLAYER, RouteExecutors.virtualThreads())
            .domain(GUILD, RouteExecutors.virtualThreads())
            .domain(ROOM, RouteExecutors.virtualThreads())
            .businessIdDomains(List.of(PLAYER)).build();
    private final GameContext role = new GameContext(0, 0, ROLE, 1001, Metadata.empty());

    @AfterEach void stop() { runtime.close(); }

    @Test void onlyDeclaredDomainsCanUseTheBusinessId() {
        @Domain(ROOM) class Missing { @HandleMethod void chat(Chat chat) {} }
        @Domain(value = ROOM, routeKey = 0) class Zero { @HandleMethod void chat(Chat chat) {} }
        for (Object target : List.of(new Missing(), new Zero()))
            assertThrows(IllegalArgumentException.class,
                    () -> AnnotatedMethod.scan(runtime, target, HandleMethod.class, HandleMethod::routeKey));
        assertThrows(IllegalArgumentException.class, () -> handler("mine").route(GameContext.of(PLAYER, 42), new Chat("hi")));
    }

    @Test void handlerMemberOverridesTheConstantAndMethodDomainReplacesClassDomain() {
        Donate donate = new Donate(7, 100);
        assertEquals(Route.of(GUILD, 42, ROLE, 1001), handler("all").route(role, donate));
        assertEquals(Route.of(ROOM, 99, ROLE, 1001), handler("room").route(role, donate));
        assertEquals(Route.of(PLAYER, 11, ROLE, 1001), handler("fixedPlayer").route(role, donate));
        assertThrows(IllegalArgumentException.class, () -> handler("donate").route(role, new Donate(0, 100)));
    }

    @Domain(value = GUILD, routeKey = 42)
    static class Guild {
        @HandleMethod void all(Donate donate) {}
        @Domain(value = ROOM, routeKey = 99) @HandleMethod void room(Donate donate) {}
        @Domain(value = PLAYER, routeKey = 11) @HandleMethod void fixedPlayer(Donate donate) {}
        @HandleMethod(routeKey = "guildId") void donate(Donate donate) {}
        @HandleMethod(routeKey = "guildId") void apply(ApplyReq apply) {}
        @HandleMethod(routeKey = "getGuildId") void applyByGetter(ApplyReq apply) {}
        @HandleMethod(routeKey = "guildId") void derived(Derived derived) {}
        @HandleMethod(routeKey = "guildId") void boxed(Boxed boxed) {}
        @HandleMethod(routeKey = "guildId") void both(Both both) {}
        @Domain(PLAYER) @HandleMethod void mine(Chat chat) {}
        @Domain(ROOM) @HandleMethod(routeKey = "roomId") void chat(Chat chat) {} // an int, widened
    }

    @Test void aHandlerRoutesByTheMemberItsAnnotationNamesActingForTheSource() {
        AnnotatedMethod donate = handler("donate"), apply = handler("apply"), applyByGetter = handler("applyByGetter");
        assertEquals(Route.of(GUILD, 7, ROLE, 1001), donate.route(role, new Donate(7, 100)), "a record component");
        assertEquals(6, apply.route(role, new ApplyReq()).routeKey(), "a protobuf getter, by the field's name");
        assertEquals(6, applyByGetter.route(role, new ApplyReq()).routeKey(), "or by the getter's own name");
        assertEquals(5, handler("derived").route(role, new Derived()).routeKey(), "an inherited field");
        assertEquals(8, handler("boxed").route(role, new Boxed(8L)).routeKey(), "a box");
        assertThrows(IllegalArgumentException.class, () -> handler("boxed").route(role, new Boxed(null)), "a null box cannot route");
        assertEquals(1, handler("both").route(role, new Both()).routeKey());
        assertEquals(Route.of(PLAYER, 1001, ROLE, 1001), handler("mine").route(role, new Chat("hi")));
        assertEquals(Route.of(ROOM, 9, ROLE, 1001), handler("chat").route(role, new Chat("hi")));
    }

    @Test void aMemberTheMessageLacksOrThatIsNotIntegralFailsAtRegistration() {
        @Domain(GUILD) class Misspelt { @HandleMethod(routeKey = "guild") void donate(Donate donate) {} }
        @Domain(GUILD) class NotIntegral { @HandleMethod(routeKey = "guildId") void named(Named named) {} }
        assertThrows(IllegalArgumentException.class, () -> AnnotatedMethod.scan(runtime, new Misspelt(), HandleMethod.class, HandleMethod::routeKey));
        assertThrows(IllegalArgumentException.class, () -> AnnotatedMethod.scan(runtime, new NotIntegral(), HandleMethod.class, HandleMethod::routeKey));
    }

    @Test void aRouteKeyMustDeclareAnIntegralTypeEvenWhenAMethodHandleCouldConvertIt() {
        class MissingValue { void guildId() {} }
        record Dynamic(Object guildId) {}
        class Numeric { Number guildId = 1L; }
        @Domain(GUILD) class NoValue { @HandleMethod(routeKey = "guildId") void handle(MissingValue msg) {} }
        @Domain(GUILD) class AnyValue { @HandleMethod(routeKey = "guildId") void handle(Dynamic msg) {} }
        @Domain(GUILD) class AnyNumber { @HandleMethod(routeKey = "guildId") void handle(Numeric msg) {} }
        for (Object target : List.of(new NoValue(), new AnyValue(), new AnyNumber()))
            assertThrows(IllegalArgumentException.class,
                    () -> AnnotatedMethod.scan(runtime, target, HandleMethod.class, HandleMethod::routeKey));
    }

    private AnnotatedMethod handler(String name) {
        List<AnnotatedMethod> methods = AnnotatedMethod.scan(runtime, new Guild(), HandleMethod.class, HandleMethod::routeKey);
        return methods.stream().filter(method -> method.method().getName().equals(name)).findFirst().orElseThrow();
    }
}
