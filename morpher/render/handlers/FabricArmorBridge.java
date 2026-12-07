package azbd.morpher.render.handlers;

import azbd.morpher.util.LogOnce;
import net.fabricmc.fabric.api.client.rendering.v1.ArmorRenderer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.model.ModelPart;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.entity.model.BipedEntityModel;
import net.minecraft.client.render.entity.model.EntityModelLayers;
import net.minecraft.client.render.entity.model.PlayerEntityModel;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.MathHelper;
import org.joml.Matrix4f;
import software.bernie.geckolib.cache.object.BakedGeoModel;
import software.bernie.geckolib.cache.object.GeoBone;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;

/**
 * Puente hacia el registro ArmorRenderer de Fabric API.
 *
 * Muchos mods (p. ej. "ruleta") dibujan sus armaduras registrando un ArmorRenderer
 * en vez de usar texturas/materiales vanilla. Como el morpher cancela el render del
 * jugador (y con él el ArmorFeatureRenderer de vanilla), esas armaduras nunca se
 * dibujaban. Aquí hacemos lo mismo que hace Fabric:
 *   1) buscamos el ArmorRenderer registrado para el ítem,
 *   2) le damos un PlayerEntityModel "de contexto" posado como el morph,
 *   3) dibujamos con la misma transformación que usa vanilla.
 *
 * IMPORTANTE (volteo de matrices): la MatrixStack que llega aquí (vía
 * ArmorRenderHandler.renderAllArmor) YA viene con el volteo estándar de entidad
 * (scale(-1,-1,1)) aplicado por el pipeline de GeckoLib antes de llamar a
 * actuallyRender(). Por eso NO se debe volver a aplicar ese volteo ni el
 * translate(-1.501) que lo acompaña en el render normal de LivingEntityRenderer.
 * Ninguno de los otros métodos de ArmorRenderHandler vuelve a aplicarlo, por la
 * misma razón.
 *
 * IMPORTANTE (pose): el rig de Morpher (player_wide.geo.json / player_slim.geo.json)
 * anida los huesos varios niveles (root -> waist -> body -> body_upper -> head, por
 * ejemplo). GeoBone.getRotX/Y/Z() de un hueso solo da su rotación LOCAL (relativa a
 * su padre), no la rotación final acumulada. Copiar solo esa rotación local al
 * ModelPart de vanilla (que no tiene esa jerarquía) perdía todo el movimiento que
 * vive en los huesos intermedios (waist/body/body_upper: balanceo al caminar,
 * sentadilla, nado...), dejando el cuerpo casi congelado salvo la cabeza (que sí
 * recibe su propia rotación de mirada directamente). Por eso acumulamos la rotación
 * de toda la cadena de padres antes de pasarla al ModelPart.
 */
public final class FabricArmorBridge {

    private static Method lookupMethod;
    private static boolean lookupResolved;

    private static PlayerEntityModel<AbstractClientPlayerEntity> wideModel;
    private static PlayerEntityModel<AbstractClientPlayerEntity> slimModel;

    private FabricArmorBridge() {}

    /** true si el ítem tiene un ArmorRenderer registrado (Fabric API). */
    public static boolean hasRenderer(ItemStack stack) {
        return stack != null && !stack.isEmpty() && lookup(stack.getItem()) != null;
    }

    /**
     * @param matrices  pila de matrices en el espacio de la entidad (como en ArmorRenderHandler).
     *                  Ya incluye el volteo estándar de entidad; no se vuelve a aplicar aquí.
     * @param srcModel  modelo geo del morph, ya animado (huesos con la pose final)
     * @param slim      true si el contexto debe ser el modelo de brazos finos
     * @param scale     escala del morph (state.scale), NO viene incluida en matrices
     *                  porque GeckoLib la aplica solo al hueso raíz internamente
     * @return true si se dibujó con el renderer registrado
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean render(MatrixStack matrices, VertexConsumerProvider buffers,
                                 PlayerEntity player, ItemStack stack, EquipmentSlot slot,
                                 int light, BakedGeoModel srcModel, boolean slim, float scale) {
        if (srcModel == null || player == null) return false;

        ArmorRenderer armorRenderer = lookup(stack.getItem());
        if (armorRenderer == null) return false;

        PlayerEntityModel<AbstractClientPlayerEntity> context = getContextModel(slim);
        if (context == null) return false;

        poseFromBones(context, srcModel);

        matrices.push();
        try {
            // Confirmado probando en juego: matrices SÍ necesita el volteo estándar de
            // entidad (scale(-1,-1,1)) aquí mismo; no venía incluido de antes como se
            // pensaba. El translate(0,-1.501,0) de LivingEntityRenderer NO hace falta
            // (probado por separado), solo el volteo.
            matrices.scale(scale, scale, scale);
            matrices.scale(-1.0F, -1.0F, 1.0F);

            armorRenderer.render(matrices, buffers, stack, (LivingEntity) player, slot, light,
                    (BipedEntityModel) context);
            return true;
        } catch (Throwable t) {
            LogOnce.warn("fabric-armor-" + t.getClass().getName(),
                    "[Morpher] ArmorRenderer de Fabric falló; se usará el render por defecto.", t);
            return false;
        } finally {
            matrices.pop();
        }
    }

    /** Llamar al recargar recursos: los ModelPart viejos ya no son válidos. */
    public static void clearCache() {
        wideModel = null;
        slimModel = null;
    }

    // ------------------------------------------------------------------ modelo de contexto

    private static PlayerEntityModel<AbstractClientPlayerEntity> getContextModel(boolean slim) {
        try {
            if (slim) {
                if (slimModel == null) {
                    slimModel = new PlayerEntityModel<>(MinecraftClient.getInstance().getEntityModelLoader()
                            .getModelPart(EntityModelLayers.PLAYER_SLIM), true);
                }
                return slimModel;
            }
            if (wideModel == null) {
                wideModel = new PlayerEntityModel<>(MinecraftClient.getInstance().getEntityModelLoader()
                        .getModelPart(EntityModelLayers.PLAYER), false);
            }
            return wideModel;
        } catch (Throwable t) {
            LogOnce.warn("fabric-armor-ctx", "[Morpher] No se pudo crear el modelo de contexto de armadura.", t);
            return null;
        }
    }

    // ------------------------------------------------------------------ pose geo -> ModelPart

    private static void poseFromBones(PlayerEntityModel<?> m, BakedGeoModel src) {
        apply(m.head, bone(src, "head"));
        m.hat.copyTransform(m.head);
        apply(m.body, bone(src, "body"));
        apply(m.rightArm, bone(src, "right_arm"));
        apply(m.leftArm, bone(src, "left_arm"));
        apply(m.rightLeg, bone(src, "right_leg"));
        apply(m.leftLeg, bone(src, "left_leg"));
    }

    private static GeoBone bone(BakedGeoModel model, String name) {
        return model.getBone(name).orElse(null);
    }

    /**
     * Posiciona un ModelPart de vanilla según un GeoBone del rig de Morpher.
     *
     * Rotación: se acumula la de TODA la cadena de padres (root -> ... -> b),
     * porque este rig anida los huesos y el movimiento real (caminar, agachado,
     * nadar, balanceo de cuerpo) suele vivir en huesos intermedios como "waist"
     * o "body", no solo en el hueso final.
     *
     * Posición: se mantiene como offset aditivo simple sobre el pivote propio
     * del ModelPart de vanilla (igual que antes), ya que las dos jerarquías usan
     * convenciones de coordenadas distintas y GeoBone.getPosX/Y/Z() representa el
     * desplazamiento de animación (delta), no una posición absoluta. Esto es
     * consistente con cómo el resto del mod (GeoBoneUtils.copyAnimations) trata
     * la posición en otros lugares.
     */
    private static void apply(ModelPart part, GeoBone b) {
        part.resetTransform();
        if (b == null) return;

        float[] euler = accumulatedEuler(b);
        part.pitch = -euler[0];
        part.yaw = -euler[1];
        part.roll = euler[2];

        part.pivotX += b.getPosX();
        part.pivotY -= b.getPosY();
        part.pivotZ += b.getPosZ();
    }

    /**
     * Combina la rotación local de 'bone' con la de todos sus padres (hasta la
     * raíz), en el mismo orden en que GeckoLib las compondría al renderizar el
     * hueso real, y la devuelve como ángulos de Euler (rotX, rotY, rotZ) en
     * radianes. Usa la misma convención de ejes (rotateZ, luego rotateY, luego
     * rotateX) y la misma fórmula de descomposición que ya usa este mod en
     * ArmorAutoHandler.applyLocalMatrix, para mantener coherencia.
     */
    private static float[] accumulatedEuler(GeoBone bone) {
        ArrayDeque<GeoBone> chain = new ArrayDeque<>();
        for (GeoBone current = bone; current != null; current = current.getParent()) {
            chain.push(current); // deja la raíz al frente y 'bone' al final
        }

        Matrix4f combined = new Matrix4f();
        for (GeoBone current : chain) {
            combined.rotateZ(current.getRotZ())
                    .rotateY(current.getRotY())
                    .rotateX(current.getRotX());
        }

        return matrixToEuler(combined);
    }

    /** Extrae ángulos de Euler (orden Z, Y, X) de una matriz de rotación pura. */
    private static float[] matrixToEuler(Matrix4f m) {
        float r00 = m.m00(), r10 = m.m01(), r20 = m.m02();
        float r11 = m.m11(), r21 = m.m12();
        float r12 = m.m21(), r22 = m.m22();

        float rotY = (float) Math.asin(MathHelper.clamp(-r20, -1.0F, 1.0F));
        float rotX, rotZ;
        if (Math.abs(r20) < 0.99999F) {
            rotX = (float) Math.atan2(r21, r22);
            rotZ = (float) Math.atan2(r10, r00);
        } else {
            rotX = (float) Math.atan2(-r12, r11);
            rotZ = 0.0F;
        }
        return new float[]{rotX, rotY, rotZ};
    }

    // ------------------------------------------------------------------ lookup (reflexión)

    private static ArmorRenderer lookup(Item item) {
        if (!lookupResolved) resolveLookup();
        if (lookupMethod == null) return null;
        try {
            return (ArmorRenderer) lookupMethod.invoke(null, item);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * El registro vive en una clase "impl" de Fabric API (no es API pública), así que
     * se busca por reflexión: método estático (Item) -> ArmorRenderer.
     */
    private static synchronized void resolveLookup() {
        if (lookupResolved) return;
        lookupResolved = true;
        try {
            Class<?> impl = Class.forName("net.fabricmc.fabric.impl.client.rendering.ArmorRendererRegistryImpl");
            for (Method method : impl.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                        && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == Item.class
                        && ArmorRenderer.class.isAssignableFrom(method.getReturnType())) {
                    method.setAccessible(true);
                    lookupMethod = method;
                    return;
                }
            }
            LogOnce.warn("fabric-armor-lookup", "[Morpher] No se encontró el método de consulta de ArmorRenderer.", null);
        } catch (Throwable t) {
            LogOnce.warn("fabric-armor-lookup", "[Morpher] El registro ArmorRenderer de Fabric no está disponible.", t);
        }
    }
}