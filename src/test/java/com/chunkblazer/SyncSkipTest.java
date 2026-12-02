/*
 * Copyright (c) 2026, btwinnn
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 */

package com.chunkblazer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import com.chunkblazer.api.ChunkBlazerApiClient;
import com.chunkblazer.api.PlayerSyncRequest;
import com.chunkblazer.api.PlayerSyncResponse;
import com.google.gson.Gson;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The periodic sync skips a body the server already has, so a slow upload isn't filled
 * every 30 seconds with the same save. Anything that changes still goes straight up.
 */
@ExtendWith(MockitoExtension.class)
class SyncSkipTest
{
	@Mock
	private ChunkBlazerConfig config;
	@Mock
	private ConfigManager configManager;
	@Mock
	private Client client;
	@Mock
	private Player player;
	@Mock
	private ClientThread clientThread;
	@Mock
	private ChunkBlazerApiClient apiClient;

	private ChunkBlazerPlugin plugin;
	private java.util.Map<String, String> writes;
	private final List<PlayerSyncRequest> sent = new ArrayList<>();
	private boolean serverAccepts = true;

	@BeforeEach
	void setUp() throws Exception
	{
		plugin = new ChunkBlazerPlugin();
		set("config", config);
		set("configManager", configManager);
		set("client", client);
		set("clientThread", clientThread);
		set("apiClient", apiClient);
		set("gson", new Gson());
		set("serverLoginDone", true);
		set("serverStateMerged", true);
		writes = RsProfileTestSupport.install(configManager, config);

		lenient().when(config.apiEnabled()).thenReturn(true);
		lenient().when(config.completedTasks()).thenReturn("obtain_egg,defeat_duck");
		lenient().when(client.getGameState()).thenReturn(GameState.LOGGED_IN);
		lenient().when(client.getLocalPlayer()).thenReturn(player);
		lenient().when(client.getAccountHash()).thenReturn(42L);
		lenient().when(player.getName()).thenReturn("Chunky Bran");
		lenient().when(apiClient.currentApiKey()).thenReturn("key");
		doAnswer(inv ->
		{
			((Runnable) inv.getArgument(0)).run();
			return null;
		}).when(clientThread).invoke(any(Runnable.class));
		when(apiClient.syncPlayerState(any())).thenAnswer(inv ->
		{
			sent.add(inv.getArgument(0));
			PlayerSyncResponse r = new PlayerSyncResponse();
			r.setSuccess(serverAccepts);
			return CompletableFuture.completedFuture(r);
		});
	}

	private void set(String name, Object value) throws Exception
	{
		Field f = ChunkBlazerPlugin.class.getDeclaredField(name);
		f.setAccessible(true);
		f.set(plugin, value);
	}

	private void sync() throws Exception
	{
		Method m = ChunkBlazerPlugin.class.getDeclaredMethod("syncToServer");
		m.setAccessible(true);
		m.invoke(plugin);
	}

	/**
	 * A save the server already has isn't sent again; a new completion is, at once. The
	 * completion's targets ride the first sync, so the one after differs by dropping them
	 * and goes too, then it settles.
	 */
	@Test
	void unchangedSyncSkipped() throws Exception
	{
		sync();
		sync();
		sync();
		assertEquals(2, sent.size(), "targets, then the settled save, then nothing");
		assertEquals("2", writes.get("targetsSentThrough"));

		when(config.completedTasks()).thenReturn("obtain_egg,defeat_duck,cook_shrimp");
		sync();
		assertEquals(3, sent.size(), "a new completion goes up on the next tick");
		assertTrue(sent.get(2).getCompletedTasks().contains("cook_shrimp"));
		assertTrue(sent.get(2).getTimestamp() > 0, "the sent copy still carries its timestamp");
		sync();
		sync();
		assertEquals(4, sent.size());
	}

	/**
	 * Walking into another chunk changes nothing the server keeps, so it doesn't send the
	 * save again. Tasks still read the region locally.
	 */
	@Test
	void walkingDoesntSync() throws Exception
	{
		sync();
		sync();
		set("lastRegionId", 12850);
		sync();
		set("lastRegionId", 12851);
		sync();
		assertEquals(2, sent.size(), "targets, then the settled save; walking adds nothing");
	}

	/** Sync is the server's heartbeat, so an unchanged one still goes out once a minute has passed. */
	@Test
	void keepaliveStillSends() throws Exception
	{
		sync();
		sync();
		sync();
		assertEquals(2, sent.size());
		set("lastSyncSuccessMs", System.currentTimeMillis() - 61_000L);
		sync();
		assertEquals(3, sent.size());
	}

	/** A refused sync doesn't count as delivered: the same body goes again next tick. */
	@Test
	void failedSyncRetries() throws Exception
	{
		serverAccepts = false;
		sync();
		sync();
		assertEquals(2, sent.size(), "a refused sync is resent");
		serverAccepts = true;
		sync();
		sync();
		sync();
		assertEquals(4, sent.size(), "accepted, settled, then skipped");
	}
}
