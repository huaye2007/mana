package cn.managame.example.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.spi.EntityType;
import cn.managame.example.login.User;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import org.junit.jupiter.api.Test;

class JacksonJsonCodecTest {
    static class Scores {
        Set<BigDecimal> values = new ConcurrentSkipListSet<>(Comparator.comparing(BigDecimal::toPlainString));
    }

    @Test
    void onlyTheEntityComparatorDecidesWhichScoresAreDistinct() {
        var codec = new JacksonJsonCodec();
        var field = EntityType.of(Scores.class).fields().getFirst();
        var scores = new Scores();
        var values = List.of(new BigDecimal("1.0"), new BigDecimal("1.00"));
        scores.values.addAll(values);
        var loaded = new Scores();
        field.set(loaded, codec.decode(codec.encode(scores.values), field.valueType()));
        assertEquals(values, List.copyOf(loaded.values));
    }

    static class Prices {
        Map<BigDecimal, Long> values = new ConcurrentSkipListMap<>(Comparator.comparing(BigDecimal::toPlainString));
    }

    @Test
    void loadingPricesPreservesKeysWithDifferentScales() {
        var codec = new JacksonJsonCodec();
        var field = EntityType.of(Prices.class).fields().getFirst();
        var prices = new Prices();
        prices.values.put(new BigDecimal("1.0"), 7L);
        prices.values.put(new BigDecimal("1.00"), 8L);
        var loaded = new Prices();
        field.set(loaded, codec.decode(codec.encode(prices.values), field.valueType()));
        assertEquals(prices.values, loaded.values);
        assertEquals(List.copyOf(prices.values.keySet()), List.copyOf(loaded.values.keySet()));
    }

    static class Keys {
        Map<Integer, Long> roles = new ConcurrentHashMap<>();
        Map<Long, Integer> epochs = new ConcurrentHashMap<>();
    }

    @Test
    void numericKeysCannotOverwriteEachOtherWhileLoading() {
        var codec = new JacksonJsonCodec();
        for (var field : EntityType.of(Keys.class).fields()) {
            var type = field.valueType();
            assertThrows(IllegalArgumentException.class, () -> codec.decode("{\"1\":111,\"01\":222}", type));
            assertThrows(IllegalArgumentException.class, () -> codec.decode("{\"1\":111,\"1\":222}", type));
            assertEquals("{\"-1\":222}", codec.encode(codec.decode("{\"-1\":222}", type)));
        }
    }

    @Test
    void replacingRoleIdsKeepsAConcurrentMapOwnedByTheUser() {
        var user = new User(1);
        var input = new HashMap<>(Map.of(1, 9L));
        user.setRoleIdMap(input);
        input.clear();
        assertInstanceOf(ConcurrentHashMap.class, user.getRoleIdMap());
        assertEquals(Map.of(1, 9L), user.getRoleIdMap());
        user.setRoleIdMap(null);
        user.getRoleIdMap().put(2, 10L);
        assertEquals(Map.of(2, 10L), user.getRoleIdMap());
    }

    static class Inventory {
        Map<String, List<Long>> items = new ConcurrentHashMap<>();
    }

    static class Rewards {
        List<List<Long>> items = new CopyOnWriteArrayList<>();
    }

    static class Badges {
        Set<Long> earned = new CopyOnWriteArraySet<>();
        Set<Long> active = ConcurrentHashMap.newKeySet();
    }

    @Test
    void restoresBothConcurrentSetTypesWithLongElementsAndNoDuplicates() {
        var codec = new JacksonJsonCodec();
        var badges = new Badges();
        for (var field : EntityType.of(Badges.class).fields())
            field.set(badges, codec.decode("[6,7,6]", field.valueType()));
        assertInstanceOf(CopyOnWriteArraySet.class, badges.earned);
        assertInstanceOf(ConcurrentHashMap.KeySetView.class, badges.active);
        assertEquals(Set.of(6L, 7L), badges.earned);
        assertEquals(badges.earned, badges.active);
        assertTrue(badges.active.add(8L));
    }

    @Test
    void decodesNestedListsInBulkWithTheirElementTypesAndNulls() {
        var codec = new JacksonJsonCodec();
        var field = EntityType.of(Rewards.class).fields().getFirst();
        var rewards = new Rewards();
        field.set(rewards, codec.decode("[[5,null,8],[]]", field.valueType()));
        assertInstanceOf(CopyOnWriteArrayList.class, rewards.items);
        assertInstanceOf(CopyOnWriteArrayList.class, rewards.items.getFirst());
        assertEquals(java.util.Arrays.asList(5L, null, 8L), rewards.items.getFirst());
        rewards.items.getLast().add(9L);
        assertEquals("[[5,null,8],[9]]", codec.encode(rewards.items));
    }

    @Test
    void aClearAfterIterationStartsDoesNotBreakTheJsonWrite() {
        var codec = new JacksonJsonCodec();
        var items = new CopyOnWriteArrayList<>(List.of(5L, 8L)) {
            @Override public Iterator<Long> iterator() {
                var snapshot = super.iterator();
                clear();
                return snapshot;
            }

            @Override public Long get(int index) {
                throw new AssertionError("an index is no longer valid after clear()");
            }
        };
        var inventory = new Inventory();
        inventory.items.put("bag", items);
        String json = codec.encode(inventory.items);
        assertTrue(items.isEmpty());
        var type = EntityType.of(Inventory.class).fields().getFirst().valueType();
        var loaded = assertInstanceOf(ConcurrentHashMap.class, codec.decode(json, type));
        assertInstanceOf(CopyOnWriteArrayList.class, loaded.get("bag"));
        assertEquals(List.of(5L, 8L), loaded.get("bag"));
    }
}
