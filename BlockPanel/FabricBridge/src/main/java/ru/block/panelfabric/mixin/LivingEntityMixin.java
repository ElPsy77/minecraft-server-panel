package ru.block.panelfabric.mixin;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.block.panelfabric.PlayerSettings;

@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {
    @Inject(method="dropAllDeathLoot", at=@At("HEAD"), cancellable=true)
    private void blockpanel$keepPlayerInventory(ServerLevel level, DamageSource source, CallbackInfo ci) {
        if ((Object)this instanceof ServerPlayer player && Boolean.parseBoolean(PlayerSettings.get(player.getUUID().toString(),"keepInventory","false"))) ci.cancel();
    }
}
