package dev.blacksmith.mixin;

import dev.blacksmith.Blacksmith;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.screen.slot.SlotActionType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lets the learn mode see which inventory slots you click (and with what on the cursor). */
@Mixin(ClientPlayerInteractionManager.class)
public class ClickSlotMixin {
	@Inject(method = "clickSlot", at = @At("HEAD"))
	private void blacksmith$onClick(int syncId, int slotId, int button, SlotActionType actionType, PlayerEntity player, CallbackInfo ci) {
		Blacksmith.onClickSlot(syncId, slotId, button, actionType);
	}
}
