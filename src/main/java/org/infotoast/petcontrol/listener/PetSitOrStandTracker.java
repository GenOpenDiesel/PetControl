package org.infotoast.petcontrol.listener;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import net.minecraft.world.entity.TamableAnimal;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.infotoast.petcontrol.PetControl;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pilnuje, czy oswojony zwierzak siadl lub wstal, i wysyla o tym PetSitOrStandEvent.
 *
 * Wczesniej ta klasa co 3 ticki przelatywala przez WSZYSTKIE encje we wszystkich swiatach
 * (razem z budowaniem nowej listy przez stream) - przy kilku tysiacach mobow to byly dziesiatki
 * tysiecy iteracji na sekunde na glownym watku. Teraz utrzymujemy rejestr samych oswajalnych
 * zwierzat, aktualizowany eventami wejscia/wyjscia encji ze swiata, i sprawdzamy tylko je.
 */
public class PetSitOrStandTracker implements Listener {
    // Stan siadania zmienia sie rzadko i nie ma na to wlasnego eventu, wiec dalej odpytujemy -
    // ale 2 razy na sekunde i tylko po zwierzakach, a nie po calym swiecie
    // (kazdy zwierzak na swoim schedulerze encji - dziala tak samo na Paperze i na Folii).
    private static final long CHECK_INTERVAL_TICKS = 10L;

    private final PetControl plugin;
    // Folia: kazdy zwierzak ma wlasne zadanie na swoim schedulerze encji (watek jego regionu),
    // wiec mapy sa wspolbiezne - dotykaja ich watki roznych regionow.
    private final Map<UUID, ScheduledTask> trackedPets = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> lastState = new ConcurrentHashMap<>();
    private volatile boolean running = false;

    public PetSitOrStandTracker(PetControl plugin) {
        this.plugin = plugin;
    }

    public void start() {
        running = true;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        // Przy /reload czesc encji jest juz w swiecie - zbieramy je raz, na starcie.
        for (World world : plugin.getServer().getWorlds()) {
            for (Entity entity : world.getEntities()) {
                trackIfPet(entity);
            }
        }
    }

    public void stop() {
        running = false;
        HandlerList.unregisterAll(this);
        for (ScheduledTask task : trackedPets.values()) {
            task.cancel();
        }
        trackedPets.clear();
        lastState.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityAddToWorld(EntityAddToWorldEvent event) {
        trackIfPet(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoveFromWorld(EntityRemoveFromWorldEvent event) {
        // Bez tego mapa stanu rosla w nieskonczonosc - kazdy zabity zwierzak zostawal w niej do restartu.
        untrack(event.getEntity().getUniqueId());
    }

    private void untrack(UUID uuid) {
        ScheduledTask task = trackedPets.remove(uuid);
        if (task != null) {
            task.cancel();
        }
        lastState.remove(uuid);
    }

    private void trackIfPet(Entity entity) {
        if (!running || asTamable(entity) == null) {
            return;
        }
        UUID uuid = entity.getUniqueId();
        // Zadanie konczy sie samo, gdy encja zniknie ze swiata; mapy sprzata onEntityRemoveFromWorld.
        ScheduledTask task = entity.getScheduler().runAtFixedRate(plugin, t -> check(uuid, entity, t),
                null, CHECK_INTERVAL_TICKS, CHECK_INTERVAL_TICKS);
        if (task == null) {
            return;
        }
        ScheduledTask previous = trackedPets.put(uuid, task);
        if (previous != null && previous != task) {
            previous.cancel();
        }
    }

    private TamableAnimal asTamable(Entity entity) {
        if (!(entity instanceof CraftEntity craftEntity)) {
            return null;
        }
        return (craftEntity.getHandleRaw() instanceof TamableAnimal tamable) ? tamable : null;
    }

    private void check(UUID uuid, Entity entity, ScheduledTask self) {
        TamableAnimal tameable = asTamable(entity);
        if (tameable == null || !entity.isValid()) {
            self.cancel();
            // remove(key, value) - nie ruszamy zadania nowszej encji o tym samym UUID
            if (trackedPets.remove(uuid, self)) {
                lastState.remove(uuid);
            }
            return;
        }
        if (!tameable.isTame()) {
            return;
        }

        boolean current = tameable.isOrderedToSit();
        Boolean previous = lastState.put(uuid, current);
        if (previous != null && previous == current) {
            return;
        }
        if (previous == null && !current) {
            // Pierwsze spotkanie ze stojacym zwierzakiem to nie jest zmiana stanu.
            return;
        }

        UUID ownerUUID = (tameable.getOwnerReference() != null) ? tameable.getOwnerReference().getUUID() : null;
        if (ownerUUID == null) {
            plugin.getLogger().warning("Failed to find owner for tamed animal with UUID: " + uuid);
            return;
        }

        plugin.getServer().getPluginManager().callEvent(new PetSitOrStandEvent(entity, ownerUUID, current));
    }
}
