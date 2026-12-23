package com.dianzhong.creatid;

import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * 客户端事件挂接（独立类隔离，避免独立服务端加载任何客户端或 JEI 类）。
 */
final class CreatIdClientHooks {
    private CreatIdClientHooks() {
    }

    static void register() {
        if (!ModList.get().isLoaded("jei")) {
            return;
        }
        NeoForge.EVENT_BUS.addListener((ClientTickEvent.Post event) ->
                com.dianzhong.creatid.jei.JeiReconciler.clientTick());
    }
}
