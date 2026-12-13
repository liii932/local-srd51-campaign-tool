package com.dndtool.service.storage;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.FinalSpellcasting;
import com.dndtool.module.composition.Schema2CompositionKernel.FinalSpell;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.service.Schema2ChannelDivinityRules;
import com.dndtool.service.Schema2CombatRules;
import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatState.AttackAttempt;
import com.dndtool.service.Schema2CombatState.Battle;
import com.dndtool.service.Schema2CombatState.CastInput;
import com.dndtool.service.Schema2CombatState.Command;
import com.dndtool.service.Schema2CombatState.Combatant;
import com.dndtool.service.Schema2CombatState.Cover;
import com.dndtool.service.Schema2CombatState.Flow;
import com.dndtool.service.Schema2CombatState.Frame;
import com.dndtool.service.Schema2CombatState.Kind;
import com.dndtool.service.Schema2CombatState.Stage;
import com.dndtool.service.Schema2CombatState.Status;
import com.dndtool.service.Schema2ObservationRules;
import com.dndtool.service.Schema2FeatureSupport;
import com.dndtool.service.Schema2SpellRules;
import com.google.gson.JsonObject;
import java.util.*;

/** Current scene dependencies and the read-only turn budget used by both tables. */
final class CampaignCombatView {
    private CampaignCombatView() { }

    /** Host-only, transient projections. Never copy the complete roster into a player's view. */
    static JsonObject attackTotals(Schema2CombatHistory.History history) {
        var totals = new JsonObject();
        for (var event : history.events()) {
            for (var flow : event.after().flows()) for (var attack : flow.attacks()) {
                totals.addProperty(attack.frameKey().toString(), attack.monsterAttack() == null
                        ? weaponAttackTotal(attack) : attack.selectedD20() + attack.monsterAttack().hitBonus());
            }
        }
        return totals;
    }

    record CastChoice(UUID actorId, CastInput input, int maxTargets) { }

    // Enumerate single-target options, never the power set. The full selection is rechecked on submission.
    static List<CastChoice> castChoices(Map<UUID, Schema2CombatRules.Context> roster, Battle battle,
                                        ProductionSchema2Projection material) {
        var choices = new ArrayList<CastChoice>();
        var rules = new Schema2CombatRules();
        for (var member : roster.entrySet()) {
            var actor = member.getKey();
            if (battle.status() == Status.ACTIVE && !actor.equals(battle.activeActor())) continue;
            var caster = member.getValue().character();
            for (var row : material.projection().rules()) {
                if (!row.enabled()) continue;
                if (row instanceof FinalSpellcasting life) {
                    var profile = life.definition();
                    if (caster.resources().stream().noneMatch(r -> r.identity().equals(profile.slotResource()) && r.current() > 0)) continue;
                    var implementsHeld = caster.equipment().stream().filter(item -> item.item().equals(profile.materialItem())
                            && Set.of("MAIN_HAND", "OFF_HAND").contains(item.location())).toList();
                    for (var target : roster.keySet()) {
                        offer(choices, rules, roster, battle, actor,
                                new CastInput(row.identity(), profile.cureWounds(), List.of(target), null), 1);
                        for (var item : implementsHeld) offer(choices, rules, roster, battle, actor,
                                new CastInput(row.identity(), profile.bless(), List.of(target), item.itemId()), 3);
                    }
                } else if (row instanceof FinalSpell spell && Schema2SpellRules.BURNING_HANDS.equals(spell.definition().algorithm())
                        && caster.spellbook() != null && caster.spellbook().prepared().contains(row.identity())) {
                    for (int level = 1; level <= 3; level++) for (int direction = 0; direction < 8; direction++)
                        offer(choices, rules, roster, battle, actor,
                                new CastInput(caster.spellbook().castingRule(), row.identity(), List.of(), null, level, null, direction), 0);
                }
            }
        }
        return List.copyOf(choices);
    }

    private static void offer(List<CastChoice> choices, Schema2CombatRules rules, Map<UUID, Schema2CombatRules.Context> roster,
                              Battle battle, UUID actor, CastInput cast, int maxTargets) {
        try {
            rules.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster, battle, Command.cast(actor, cast));
            choices.add(new CastChoice(actor, cast, maxTargets));
        } catch (IllegalArgumentException unavailable) {
            // No dice or state changes. Reaction spells have their own window-specific candidates.
        }
    }

    record CantripChoice(RuleIdentity castingRule, RuleIdentity spell, UUID target) {
        Command command(UUID actor) {
            return Command.cast(actor, new CastInput(castingRule, spell, List.of(target), null, 0, null));
        }
    }

    record SculptSpellChoice(RuleIdentity castingRule, RuleIdentity spell, int direction, List<UUID> targets) { }

    static List<SculptSpellChoice> sculptSpellChoices(Map<UUID, Schema2CombatRules.Context> roster, Battle battle) {
        if (battle.status() != Status.ACTIVE || battle.activeFlow() != null) return List.of();
        UUID actor = battle.activeActor();
        if (actor == null) return List.of();
        var context = roster.get(actor);
        if (context == null || context.character().spellbook() == null) return List.of();
        var book = context.character().spellbook();
        var choices = new ArrayList<SculptSpellChoice>();
        var rules = new Schema2CombatRules();
        for (var spell : book.prepared()) {
            for (int direction = 0; direction < 8; direction++) {
                var cast = new CastInput(book.castingRule(), spell, List.of(), null, 1, null, direction);
                try {
                    var targets = Schema2SpellRules.sculptSpellTargets(roster, battle, actor, cast);
                    if (targets.isEmpty()) continue;
                    rules.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster, battle,
                            Command.cast(actor, cast));
                    choices.add(new SculptSpellChoice(book.castingRule(), spell, direction, targets));
                } catch (IllegalArgumentException unavailable) {
                    // The generic form still submits through the normal cast validation.
                }
            }
        }
        return List.copyOf(choices);
    }

    static Map<UUID, Schema2CombatRules.Context> roster(CampaignDomainData.State state, Battle battle,
            ProductionSchema2Projection material) {
        var scene = CampaignSpaceData.Ref.scene(battle.combatId());
        var local = state.space().scene(scene.id());
        var grid = new Schema2CombatRules.SceneGrid(local.width(), local.height());
        long second = state.space().clock(scene).second();
        Set<UUID> participants = new HashSet<>();
        battle.combatants().forEach(actor -> participants.add(actor.characterId()));
        Map<UUID, Schema2CombatRules.Context> roster = new LinkedHashMap<>();
        for (var character : state.characters()) {
            if (!participants.contains(character.id())) continue;
            var position = CampaignSpaceCommands.position(state, character.id());
            if (position != null && scene.equals(position.space()))
                roster.put(character.id(), new Schema2CombatRules.Context(material, character.initial(), character.history().current(), second, grid));
        }
        return Schema2CombatRules.sceneRoster(roster, material, second, grid);
    }

    static JsonObject turnBudget(Map<UUID, Schema2CombatRules.Context> roster, Battle battle, Combatant actor) {
        int speed = new Schema2CombatRules().speed(roster, battle, actor.characterId());
        JsonObject budget = new JsonObject();
        budget.addProperty("actionsRemaining", actor.actionsRemaining());
        budget.addProperty("bonusActionsRemaining", actor.bonusActionsRemaining());
        budget.addProperty("reactionAvailable", actor.reactionAvailable());
        budget.addProperty("movementRemainingHalfFeet", actor.remainingMovementHalfFeet(speed));
        budget.addProperty("surprised", battle.surprised(actor.characterId()));
        return budget;
    }

    static AttackAttempt pendingSneakAttack(Flow flow, Frame leaf) {
        if (leaf.stage() != Stage.SNEAK_ATTACK_CHOICE) return null;
        return flow.attacks().stream().filter(attack -> leaf.frameKey().equals(attack.frameKey()))
                .findFirst().orElseThrow();
    }

    static AttackAttempt pendingKnockout(Flow flow, Frame leaf) {
        if (leaf.stage() != Stage.KNOCKOUT_CHOICE) return null;
        return flow.attacks().stream().filter(attack -> leaf.frameKey().equals(attack.frameKey()))
                .findFirst().orElseThrow();
    }

    static int weaponAttackTotal(AttackAttempt attack) {
        return attack.selectedD20() + attack.abilityModifier() + attack.proficiencyBonus()
                + Objects.requireNonNullElse(attack.blessingD4(), 0);
    }

    static List<UUID> weaponTargets(Battle battle) {
        UUID attackerId = battle.activeActor();
        if (attackerId == null) return List.of();
        Combatant attacker = battle.combatants().stream().filter(actor -> actor.characterId().equals(attackerId))
                .findFirst().orElseThrow();
        List<UUID> targets = new ArrayList<>();
        for (Combatant defender : battle.combatParticipants()) {
            if (defender.side() == attacker.side()) continue;
            var aim = Schema2ObservationRules.knownPosition(battle, attackerId, defender.characterId());
            if (aim != null && Schema2ObservationRules.cover(battle, attacker.position(), aim) != Cover.TOTAL)
                targets.add(defender.characterId());
        }
        return List.copyOf(targets);
    }

    record MonsterAttackChoice(EntryIdentity action, List<UUID> targets) { }

    static List<MonsterAttackChoice> monsterAttackChoices(Map<UUID, Schema2CombatRules.Context> roster, Battle battle,
            CampaignRuleContext.Metadata metadata) {
        if (battle.status() != Status.ACTIVE || battle.activeFlow() != null) return List.of();
        var monster = battle.monsters().stream().filter(candidate -> candidate.monsterId().equals(battle.activeActor()))
                .findFirst().orElse(null);
        if (monster == null) return List.of();
        var rules = new Schema2CombatRules();
        return metadata.catalog().stream().flatMap(entry -> entry.monsterAttacks().stream())
                .map(CampaignRuleContext.MonsterAttackChoice::action)
                .filter(action -> action.rule().equals(monster.monster()))
                .map(action -> new MonsterAttackChoice(action, rules.monsterAttackTargets(roster, battle, action)))
                .toList();
    }

    static boolean actionSurgeAvailable(Map<UUID, Schema2CombatRules.Context> roster, Battle battle) {
        return actionAvailable(roster, battle, Kind.ACTION_SURGE);
    }

    static boolean turnUndeadAvailable(Map<UUID, Schema2CombatRules.Context> roster, Battle battle) {
        return actionAvailable(roster, battle, Kind.TURN_UNDEAD);
    }

    static boolean withdrawAvailable(Map<UUID, Schema2CombatRules.Context> roster, Battle battle) {
        UUID actor = battle.activeActor();
        if (actor == null || battle.activeFlow() != null || !battle.handoff().arrivals().contains(actor)) return false;
        try {
            new Schema2CombatRules().preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster,
                    battle, Command.action(Kind.WITHDRAW, actor));
            return true;
        } catch (IllegalArgumentException unavailable) {
            return false;
        }
    }

    static Map<UUID, Integer> preserveLifeTargets(Map<UUID, Schema2CombatRules.Context> roster, Battle battle) {
        if (battle.status() != Status.ACTIVE || battle.activeFlow() != null || battle.activeActor() == null) return Map.of();
        try {
            return Schema2ChannelDivinityRules.preserveLifeTargets(roster, battle, battle.activeActor());
        } catch (IllegalArgumentException unavailable) {
            return Map.of();
        }
    }

    private static boolean actionAvailable(Map<UUID, Schema2CombatRules.Context> roster, Battle battle, Kind kind) {
        UUID actor = battle.activeActor();
        if (actor == null || !roster.containsKey(actor) || battle.activeFlow() != null) return false;
        try {
            new Schema2CombatRules().preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster,
                    battle, Command.action(kind, actor));
            return true;
        } catch (IllegalArgumentException unavailable) {
            return false;
        }
    }

    static List<Kind> cunningActions(Map<UUID, Schema2CombatRules.Context> roster, Battle battle) {
        if (!mayOfferCunningActions(roster, battle)) return List.of();
        var rules = new Schema2CombatRules();
        return List.of(Kind.CUNNING_DASH, Kind.CUNNING_DISENGAGE, Kind.CUNNING_HIDE).stream().filter(kind -> {
            try {
                rules.preflight(UUID.randomUUID(), battle.combatId(), battle.campaignId(), roster,
                        battle, Command.action(kind, battle.activeActor()));
                return true;
            } catch (IllegalArgumentException unavailable) { return false; }
        }).toList();
    }

    static boolean mayOfferCunningActions(Map<UUID, Schema2CombatRules.Context> roster, Battle battle) {
        if (battle.status() != Status.ACTIVE || battle.activeFlow() != null) return false;
        UUID id = battle.activeActor();
        if (id == null) return false;
        var context = roster.get(id);
        if (context == null) return false;
        var character = context.character();
        if (!"class.rogue".equals(character.characterClass().ruleKey()) || character.level() < 2
                || character.hitPoints() == 0 || character.health().dead() || battle.surprised(id)) return false;
        if (battle.combatants().stream().noneMatch(actor -> actor.characterId().equals(id) && actor.bonusActionsRemaining() > 0))
            return false;
        try {
            return Schema2FeatureSupport.hasCunningAction(context.material(), character);
        } catch (IllegalArgumentException unavailable) { return false; }
    }

    static List<CantripChoice> cantripChoices(Map<UUID, Schema2CombatRules.Context> roster, Battle battle,
            Set<UUID> audience) {
        if (battle.status() != Status.ACTIVE || battle.activeFlow() != null) return List.of();
        UUID caster = battle.activeActor();
        if (caster == null) return List.of();
        var context = roster.get(caster);
        if (context == null || context.character().knownCantrips().isEmpty()) return List.of();
        var actors = battle.combatants();
        if (actors.stream().noneMatch(actor -> actor.characterId().equals(caster) && actor.actionAvailable()))
            return List.of();
        var rules = new Schema2CombatRules();
        var seen = new HashSet<UUID>();
        for (var actor : actors) {
            UUID id = actor.characterId();
            if (audience.contains(id) && Schema2ObservationRules.visible(battle, caster, id)) seen.add(id);
        }
        var choices = new ArrayList<CantripChoice>();
        for (var known : context.character().knownCantrips()) {
            var profile = context.material().classCantrips(known.characterClass()).orElseThrow();
            var spell = profile.options().stream().filter(option -> option.identity().equals(known.spell()))
                    .findFirst().orElseThrow();
            if (spell.cantripProfile() == null) continue;
            for (var actor : actors) {
                UUID target = actor.characterId();
                if (!audience.contains(target) || Schema2ObservationRules.knownPosition(battle, caster, target) == null) continue;
                var choice = new CantripChoice(known.cantripProfile(), known.spell(), target);
                try {
                    rules.preflightCandidate(UUID.randomUUID(), roster, battle, choice.command(caster), seen);
                    choices.add(choice);
                } catch (IllegalArgumentException unavailable) {
                    // The same preflight checks range, sight, components and the caster's action on submission.
                }
            }
        }
        return List.copyOf(choices);
    }
}
