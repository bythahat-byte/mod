package dev.ballistics.mixin;

import dev.ballistics.Ballistics;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Every left click (on an entity, a block or the air): the ballista may have just fired. */
@Mixin(MinecraftClient.class)
public abstract class AttackMixin {
	@Inject(method = "doAttack", at = @At("HEAD"), require = 0)
	private void ballistics$leftClick(CallbackInfoReturnable<Boolean> cir) {
		Ballistics.onLeftClick();
	}
}
