package dev.blacksmith.mixin;

import dev.blacksmith.Anvil;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.network.packet.s2c.play.ParticleS2CPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lets the anvil bot see the particles around the anvil (the bullseyes may be particles). */
@Mixin(ClientPlayNetworkHandler.class)
public class ParticleMixin {
	@Inject(method = "onParticle", at = @At("TAIL"), require = 0)
	private void blacksmith$onParticle(ParticleS2CPacket packet, CallbackInfo ci) {
		Anvil.onParticle(packet);
	}
}
