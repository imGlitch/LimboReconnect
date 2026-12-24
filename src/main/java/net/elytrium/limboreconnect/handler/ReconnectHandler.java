/*
 * Copyright (C) 2022 - 2025 Elytrium
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package net.elytrium.limboreconnect.handler;

import static net.elytrium.limboreconnect.LimboReconnect.CONFIG;

import com.velocitypowered.api.proxy.server.PingOptions;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import net.elytrium.limboapi.api.Limbo;
import net.elytrium.limboapi.api.LimboSessionHandler;
import net.elytrium.limboapi.api.player.LimboPlayer;
import net.elytrium.limboreconnect.Config;
import net.elytrium.limboreconnect.LimboReconnect;
import net.elytrium.limboreconnect.protocol.packets.PlaySound;

public class ReconnectHandler implements LimboSessionHandler {

  private final PingOptions pingOptions = PingOptions.builder().timeout(Duration.ofMillis(CONFIG.pingTimeout)).build();
  private final LimboReconnect plugin;
  private final RegisteredServer server;
  private LimboPlayer player;
  private boolean connected = true;
  private boolean connecting = false;
  private boolean searchingHub = false;
  private boolean leaving = false;
  private long spawnTime;
  private int titleIndex = -1;
  private final PlaySound waitSound;
  private final PlaySound connectSound;

  public ReconnectHandler(LimboReconnect plugin, RegisteredServer server) {
    this.plugin = plugin;
    this.server = server;
    Config.Sounds sounds = CONFIG.sounds;
    double playerX = CONFIG.world.playerCoords.x;
    double playerY = CONFIG.world.playerCoords.y;
    double playerZ = CONFIG.world.playerCoords.z;
    this.waitSound = new PlaySound(sounds.waiting.name, playerX, playerY, playerZ, sounds.waiting.volume, sounds.waiting.pitch);
    this.connectSound = new PlaySound(sounds.connecting.name, playerX, playerY, playerZ, sounds.connecting.volume, sounds.connecting.pitch);
  }

  @Override
  public void onSpawn(Limbo server, LimboPlayer player) {
    this.player = player;
    this.player.disableFalling();
    this.player.setGameMode(CONFIG.world.gamemode);
    this.spawnTime = System.nanoTime();
    this.scheduleTick();
    this.tickMessages();
    this.sendHints();
  }

  @Override
  public void onDisconnect() {
    this.connected = false;
  }

  @Override
  public void onMove(double x, double y, double z) {
    this.waitSound.setPosition(x, y, z);
    this.connectSound.setPosition(x, y, z);
  }

  @Override
  public void onChat(String chat) {
    if (!CONFIG.hub.enabled || !chat.startsWith("/")) {
      return;
    }

    String command = chat.substring(1).split(" ", 2)[0];
    if (CONFIG.hub.commands.stream().anyMatch(command::equalsIgnoreCase)) {
      this.player.getScheduledExecutor().execute(() -> this.moveToHub(false));
    } else {
      this.sendMessage(CONFIG.messages.unknownCommand);
    }
  }

  private void scheduleTick() {
    this.player.getScheduledExecutor().schedule(this::tick, CONFIG.checkInterval, TimeUnit.MILLISECONDS);
  }

  private void tick() {
    if (!this.connected || this.leaving) {
      return;
    }

    this.server.ping(this.pingOptions).whenCompleteAsync((ping, exception) -> {
      if (!this.connected || this.leaving) {
        return;
      }

      if (exception != null) {
        if (CONFIG.debug) {
          LimboReconnect.getLogger()
              .info("{} can't ping {}", this.player.getProxyPlayer().getGameProfile().getName(), this.server.getServerInfo().getName());
        }

        if (CONFIG.hub.timeout > 0 && System.nanoTime() - this.spawnTime >= TimeUnit.MILLISECONDS.toNanos(CONFIG.hub.timeout)) {
          this.moveToHub(true);
        }

        this.scheduleTick();
      } else {
        this.connecting = true;
        this.titleIndex = -1;
        this.player.getScheduledExecutor().schedule(() -> this.leaveTo(this.server), CONFIG.joinDelay, TimeUnit.MILLISECONDS);
      }
    }, this.player.getScheduledExecutor());
  }

  /**
   * Must be called from the player's event loop.
   *
   * @param automatic true if the waiting time is over, false if the player has requested it
   */
  private void moveToHub(boolean automatic) {
    if (!this.connected || this.leaving || this.searchingHub) {
      return;
    }

    this.searchingHub = true;
    this.plugin.findOnlineHub(this.server, this.pingOptions).whenCompleteAsync((hub, exception) -> {
      this.searchingHub = false;
      // The server may come back while we are looking for a hub, so there is no need to move the player automatically anymore.
      if (!this.connected || this.leaving || automatic && this.connecting) {
        return;
      }

      if (exception == null && hub.isPresent()) {
        this.sendMessage(automatic ? CONFIG.messages.hubTimeout : CONFIG.messages.hubConnecting);
        this.leaveTo(hub.get());
      } else if (!automatic) {
        this.sendMessage(CONFIG.messages.hubUnavailable);
      }
    }, this.player.getScheduledExecutor());
  }

  private void leaveTo(RegisteredServer target) {
    if (!this.connected || this.leaving) {
      return;
    }

    this.leaving = true;
    this.player.writePacket(this.connectSound);
    this.player.getProxyPlayer().resetTitle();
    this.player.disconnect(target);
  }

  private void sendHints() {
    if (this.plugin.getHubs(this.server).isEmpty()) {
      return;
    }

    if (!CONFIG.hub.commands.isEmpty()) {
      this.sendMessage(CONFIG.messages.hubHint);
    }

    if (CONFIG.hub.timeout > 0) {
      this.sendMessage(CONFIG.messages.hubTimeoutHint.replace("{TIMEOUT}", String.valueOf(TimeUnit.MILLISECONDS.toSeconds(CONFIG.hub.timeout))));
    }
  }

  private void sendMessage(String message) {
    if (!message.isEmpty()) {
      this.player.getProxyPlayer().sendMessage(LimboReconnect.getSerializer().deserialize(message));
    }
  }

  private void tickMessages() {
    if (!this.connected || this.leaving) {
      return;
    }

    if (this.connecting) {
      this.titleIndex = (this.titleIndex + 1) % this.plugin.connectingTitles.size();
      this.player.getProxyPlayer().showTitle(this.plugin.connectingTitles.get(this.titleIndex));
    } else {
      this.titleIndex = (this.titleIndex + 1) % this.plugin.offlineTitles.size();
      this.player.getProxyPlayer().showTitle(this.plugin.offlineTitles.get(this.titleIndex));
    }
    this.player.writePacket(this.waitSound);
    this.player.getScheduledExecutor().schedule(this::tickMessages, CONFIG.messages.titles.showDelay * 50, TimeUnit.MILLISECONDS);
  }
}
