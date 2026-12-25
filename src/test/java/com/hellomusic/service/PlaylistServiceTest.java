/*
 * HelloMusic - Local music server with Unix socket control plane and HTTP media stream
 * Copyright (C) 2026 Lu Jiafan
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
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.hellomusic.service;

import com.hellomusic.model.Playlist;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 守卫「playlist.update 无实际变更不刷新 updatedAt、不落盘」这项修复。
 *
 * <p>{@link PlaylistService} 的落盘路径依赖当前工作目录下的 {@code playlists.json}，
 * 为不污染工作目录，本测试通过反射把歌单注入内部 map，且只覆盖「无变更 / 无效输入」路径
 * （该路径不触发落盘），与 {@link PlaylistTest} 的模型层约定形成呼应。</p>
 */
class PlaylistServiceTest {

    /** 反射注入歌单到 PlaylistService 内部 map，避免 createPlaylist 落盘污染工作目录。 */
    private static void inject(PlaylistService svc, Playlist p) throws Exception {
        Field f = PlaylistService.class.getDeclaredField("playlists");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Playlist> map = (Map<String, Playlist>) f.get(svc);
        map.put(p.getId(), p);
    }

    @Test
    void updateNoChangeDoesNotRefreshUpdatedAt() throws Exception {
        PlaylistService svc = new PlaylistService(null, new ObjectMapper());
        Playlist p = new Playlist("我的最爱", "描述");
        inject(svc, p);
        LocalDateTime before = p.getUpdatedAt();

        // 相同 name + description：无实际变更
        svc.updatePlaylist(p.getId(), "我的最爱", "描述");
        assertEquals(before, p.getUpdatedAt(), "无实际变更时不应刷新 updatedAt");

        // 空 name + null description：同样无变更，且空 name 不覆盖原名
        svc.updatePlaylist(p.getId(), "", null);
        assertEquals(before, p.getUpdatedAt(), "空 name / null description 不应刷新 updatedAt");
        assertEquals("我的最爱", p.getName(), "空 name 不应覆盖原歌单名");
    }

    @Test
    void updateWhitespaceNameDoesNotOverwrite() throws Exception {
        PlaylistService svc = new PlaylistService(null, new ObjectMapper());
        Playlist p = new Playlist("我的最爱", "描述");
        inject(svc, p);

        svc.updatePlaylist(p.getId(), "   ", null);

        assertEquals("我的最爱", p.getName(), "纯空白 name 不应覆盖原歌单名");
    }
}
