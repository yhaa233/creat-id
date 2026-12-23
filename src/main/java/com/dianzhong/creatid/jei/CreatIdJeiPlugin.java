package com.dianzhong.creatid.jei;

import com.dianzhong.creatid.CreatId;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.runtime.IJeiRuntime;
import net.minecraft.resources.ResourceLocation;

/**
 * creat-id 可选 JEI 插件（仅客户端装有 JEI 时由 JEI 自动加载）。
 * 在 JEI 运行时就绪后启动配方对比与自动补全任务。
 */
@JeiPlugin
public final class CreatIdJeiPlugin implements IModPlugin {
    private static final ResourceLocation UID =
            ResourceLocation.fromNamespaceAndPath(CreatId.MODID, "jei_reconciler");

    @Override
    public ResourceLocation getPluginUid() {
        return UID;
    }

    @Override
    public void onRuntimeAvailable(IJeiRuntime jeiRuntime) {
        JeiReconciler.onRuntimeAvailable(jeiRuntime);
    }

    @Override
    public void onRuntimeUnavailable() {
        JeiReconciler.onRuntimeUnavailable();
    }
}
