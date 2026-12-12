package com.liuchangking.dreamtpa.gui;

import com.liuchangking.dreamengine.api.CrossPlatformMenu;
import com.liuchangking.dreamengine.api.CrossUI;
import com.liuchangking.dreamengine.ui.ClickEvent;
import com.liuchangking.dreamtpa.DreamTPA;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TpaGuiPaginationTest {
    record Button(int slot, String label, String payload) {}
    static class View {
        final List<Button> buttons = new ArrayList<>();
        Consumer<ClickEvent<String>> click;
        List<String> targets() { return buttons.stream().filter(b -> b.payload().startsWith("send:")).map(Button::label).toList(); }
        boolean has(String payload) { return buttons.stream().anyMatch(b -> b.payload().equals(payload)); }
    }
    DreamTPA plugin;
    Player player;
    TpaGui gui;
    MockedStatic<CrossUI> ui;
    final List<View> views = new ArrayList<>();
    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        plugin = mock(DreamTPA.class);
        player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        gui = new TpaGui(plugin);
        ui = mockStatic(CrossUI.class);
        ui.when(() -> CrossUI.stringMenu(player)).thenAnswer(invocation -> {
            View view = new View(); views.add(view);
            CrossPlatformMenu<String> menu = mock(CrossPlatformMenu.class, RETURNS_SELF);
            when(menu.buttonAt(anyInt(), any(Material.class), anyString(), anyString())).thenAnswer(i -> {
                view.buttons.add(new Button(i.getArgument(0), i.getArgument(2), i.getArgument(3))); return menu;
            });
            when(menu.onClick(any())).thenAnswer(i -> { view.click = i.getArgument(0); return menu; });
            return menu;
        });
    }
    @AfterEach void close() { ui.close(); }
    View current() { return views.get(views.size() - 1); }
    void click(String payload) { current().click.accept(new ClickEvent<>(player, payload)); }
    List<String> names(int count) { return IntStream.range(0, count).mapToObj(i -> "玩家_Test" + i).toList(); }

    @ParameterizedTest @ValueSource(ints = {0, 1, 45, 46, 90, 91, 500})
    void everyCandidateIsReachableExactlyOnceWithoutOverflow(int count) {
        List<String> expected = names(count);
        when(plugin.getAvailablePlayerNames(player)).thenReturn(expected);
        gui.openSend(player);
        List<String> seen = new ArrayList<>();
        int page = 0;
        do {
            View view = current();
            assertTrue(view.buttons.stream().allMatch(b -> b.slot() >= 0 && b.slot() < 54));
            assertEquals(view.buttons.size(), view.buttons.stream().map(Button::slot).distinct().count());
            assertTrue(view.targets().size() <= 45);
            assertEquals(page > 0, view.has("previous"));
            assertTrue(view.has("manual")); assertTrue(view.has("refresh"));
            seen.addAll(view.targets());
            if (!view.has("next")) break;
            click("next"); page++;
        } while (page < 20);
        assertEquals(expected, seen);
        assertEquals(Math.max(1, (count + 44) / 45), views.size());
        assertEquals(count == 0, current().has("empty"));
    }

    @Test void navigationKeepsSnapshotAndRefreshRebuildsIt() {
        List<String> initial = new ArrayList<>(names(91));
        when(plugin.getAvailablePlayerNames(player)).thenReturn(initial);
        gui.openSend(player);
        initial.clear(); // A directory refresh cannot mutate the open view.
        click("next"); assertEquals(names(91).subList(45, 90), current().targets());
        click("previous"); assertEquals(names(91).subList(0, 45), current().targets());
        verify(plugin, times(1)).getAvailablePlayerNames(player);
        when(plugin.getAvailablePlayerNames(player)).thenReturn(List.of("新玩家"));
        click("refresh");
        assertEquals(List.of("新玩家"), current().targets());
        assertFalse(current().has("previous")); assertFalse(current().has("next"));
    }

    @Test void secondPageClickUsesExactNameAndRevalidatesThroughPlugin() {
        List<String> initial = new ArrayList<>(names(45)); initial.add("甲_Test46");
        when(plugin.getAvailablePlayerNames(player)).thenReturn(initial);
        gui.openSend(player); click("next");
        Button target = current().buttons.stream().filter(b -> b.payload().startsWith("send:")).findFirst().orElseThrow();
        assertEquals(9, target.slot()); assertEquals("甲_Test46", target.label());
        // Null click type is the same generic callback used by Bedrock forms.
        when(plugin.sendRequest(player, "甲_Test46")).thenReturn(false);
        click(target.payload()); verify(plugin).sendRequest(player, "甲_Test46");
        verify(player, never()).closeInventory();
        click("page"); verifyNoMoreInteractionsApartFromDirectoryAndSend();
    }
    void verifyNoMoreInteractionsApartFromDirectoryAndSend() {
        verify(plugin).getAvailablePlayerNames(player);
        verifyNoMoreInteractions(plugin);
    }

    @Test void staleNavigationIsClampedToValidPages() {
        when(plugin.getAvailablePlayerNames(player)).thenReturn(names(46));
        gui.openSend(player); click("previous");
        assertEquals(names(46).subList(0, 45), current().targets());
        click("next"); click("next");
        assertEquals(List.of("玩家_Test45"), current().targets());
        assertFalse(current().has("next"));
    }
}
