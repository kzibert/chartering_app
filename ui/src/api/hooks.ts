import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { toVesselRequest, vesselsApi } from './vessels';
import { companiesApi } from './companies';
import { peopleApi } from './people';
import { contactsApi } from './contacts';
import { cargoesApi } from './cargoes';
import { positionsApi } from './positions';
import { matchesApi } from './matches';
import { dataChangesApi, type DataChangeFilter } from './dataChanges';
import { lookupsApi } from './lookups';
import { settingsApi } from './settings';
import { circulationsApi } from './circulations';
import { campaignsApi } from './campaigns';
import { emailFootersApi } from './emailLibrary';
import { tenantsApi } from './tenants';
import { forgetRecent, type RecentKind } from '../recent/store';
import type {
  CargoFilter,
  MatchOutcomeRequest,
  PositionFilter,
  PositionStatus,
  VesselPositionRequest,
  CargoRequest,
  CargoStatus,
  CompanyFilter,
  CompanyRequest,
  ConfirmRequest,
  ContactRequest,
  PeopleFilter,
  PersonRequest,
  VesselCompanyRole,
  VesselExNameRequest,
  VesselFilter,
  VesselRequest,
  VesselResponse,
} from './types';

// Invalidate list/detail caches plus dashboard counts after any write.
function useInvalidator() {
  const qc = useQueryClient();
  return (...keys: string[]) => {
    keys.forEach((k) => qc.invalidateQueries({ queryKey: [k] }));
    qc.invalidateQueries({ queryKey: ['dashboard'] });
  };
}

/**
 * Mark a deleted record's detail query as gone, by writing null over it.
 *
 * The two obvious moves both end up fetching the dead id, and both were measured doing it:
 *
 * - **invalidate** refetches every matching *active* query at once, and a drawer still
 *   mounted on the record is exactly such a query;
 * - **removeQueries** leaves that same mounted observer holding nothing, so it fetches for
 *   itself — the removal happens before React has flushed the state change that would have
 *   unmounted it.
 *
 * Either way the delete's own cleanup asks the server for the id it has just deleted, and
 * the 404 lands in the notification tray while the user is still looking at the
 * confirmation popup. Writing null is what stops it: the observer *has* data, so it has no
 * reason to fetch, and the drawer falls through to the empty branch it already has for a
 * record that will not load.
 *
 * It also works when nothing clears the id at all — deleting a person from a row on the
 * People tab while their drawer sits open behind it — which is why the fix lives here
 * rather than in a rule about closing drawers first. The entry is garbage-collected on the
 * normal timer once nothing is observing it.
 *
 * The dashboard's "recently opened" trail is pruned at the same time, and for the same
 * reason: it is the one place that still holds a link to a record after it has gone from
 * every list, and following that link would otherwise land on the tombstone and sit there
 * loading forever. The cache keys for those three are named to match RecentKind exactly so
 * this cannot be wired up wrong.
 *
 * Records with no trail — a cargo — still want the tombstone half, which is the part that
 * stops an open drawer refetching a deleted id. They pass their own cache key and the
 * pruning simply does not apply to them.
 */
const RECENT_KINDS: readonly string[] = ['vessel', 'company', 'person'];

function useMarkDeleted() {
  const qc = useQueryClient();
  return (key: RecentKind | 'cargo', id: number) => {
    qc.setQueryData([key, id], null);
    if (RECENT_KINDS.includes(key)) forgetRecent(key as RecentKind, id);
  };
}

/* ---------------- lookups (long-lived) ---------------- */
const LOOKUP_OPTS = { staleTime: 1000 * 60 * 30 };
export const useVesselTypes = () =>
  useQuery({ queryKey: ['lookups', 'vessel-types'], queryFn: lookupsApi.vesselTypes, ...LOOKUP_OPTS });
export const useFlags = () =>
  useQuery({ queryKey: ['lookups', 'flags'], queryFn: lookupsApi.flags, ...LOOKUP_OPTS });
export const useRegions = () =>
  useQuery({ queryKey: ['lookups', 'regions'], queryFn: lookupsApi.regions, ...LOOKUP_OPTS });
export const usePorts = () =>
  useQuery({ queryKey: ['lookups', 'ports'], queryFn: lookupsApi.ports, ...LOOKUP_OPTS });
export const useTonnageCategories = () =>
  useQuery({ queryKey: ['lookups', 'tonnage'], queryFn: lookupsApi.tonnageCategories, ...LOOKUP_OPTS });
/**
 * The trade-area vocabulary. Long-lived like the other lookups and more so than most —
 * twenty-seven rows that change when somebody adds an alias, which is to say almost never.
 */
export const useTradeAreas = () =>
  useQuery({ queryKey: ['lookups', 'trade-areas'], queryFn: lookupsApi.tradeAreas, ...LOOKUP_OPTS });

/**
 * The greeting prefilled into WhatsApp links. Long-lived and shared: every phone row on a
 * page asks for it, and one cached answer keeps them all quoting the same message.
 */
export const useWhatsappSettings = () =>
  useQuery({ queryKey: ['settings', 'whatsapp'], queryFn: settingsApi.whatsapp, ...LOOKUP_OPTS });

/* ---------------- match ---------------- */
/**
 * Scores are computed per request, so these queries are not cached long: a position added a
 * minute ago changes the answer, and every write in this feature invalidates 'matches'.
 */
export const useMatchesForCargo = (cargoId?: number, includeRuledOut = false) =>
  useQuery({
    queryKey: ['matches', 'cargo', cargoId, includeRuledOut],
    queryFn: () => matchesApi.forCargo(cargoId as number, includeRuledOut),
    enabled: cargoId != null,
  });

export const useMatchesForPosition = (positionId?: number, includeRuledOut = false) =>
  useQuery({
    queryKey: ['matches', 'position', positionId, includeRuledOut],
    queryFn: () => matchesApi.forPosition(positionId as number, includeRuledOut),
    enabled: positionId != null,
  });

/**
 * The tuning behind every score on the tab.
 *
 * Changing it changes every score, so the mutations invalidate 'matches' wholesale rather
 * than only the settings query — a saved floor that left yesterday's list on screen would be
 * a setting that looks ignored.
 */
export const useMatchSettings = () =>
  useQuery({ queryKey: ['matches', 'settings'], queryFn: matchesApi.settings });

export function useMatchSettingsMutations() {
  const invalidate = useInvalidator();
  const update = useMutation({
    mutationFn: matchesApi.updateSettings,
    onSuccess: () => invalidate('matches'),
  });
  const reset = useMutation({
    mutationFn: matchesApi.resetSettings,
    onSuccess: () => invalidate('matches'),
  });
  return { update, reset };
}

export function useMatchMutations() {
  const invalidate = useInvalidator();
  const decide = useMutation({
    mutationFn: (v: { cargoId: number; vesselId: number; body: MatchOutcomeRequest }) =>
      matchesApi.decide(v.cargoId, v.vesselId, v.body),
    onSuccess: () => invalidate('matches'),
  });
  const clear = useMutation({
    mutationFn: (v: { cargoId: number; vesselId: number }) =>
      matchesApi.clear(v.cargoId, v.vesselId),
    onSuccess: () => invalidate('matches'),
  });
  return { decide, clear };
}

/* ---------------- open fleet ---------------- */
export const usePositions = (filter: PositionFilter) =>
  useQuery({ queryKey: ['positions', filter], queryFn: () => positionsApi.search(filter) });

export const usePosition = (id?: number) =>
  useQuery({
    queryKey: ['position', id],
    queryFn: () => positionsApi.get(id as number),
    enabled: id != null,
  });

export function usePositionMutations() {
  const invalidate = useInvalidator();
  // 'vessel' is touched because her drawer shows the position history; 'matches' because
  // Match scores live positions on every request and a new reading changes the answer.
  const touched = ['positions', 'position', 'vessel', 'matches'] as const;
  const create = useMutation({
    mutationFn: (body: VesselPositionRequest) => positionsApi.create(body),
    onSuccess: () => invalidate(...touched),
  });
  const update = useMutation({
    mutationFn: (v: { id: number; body: VesselPositionRequest }) =>
      positionsApi.update(v.id, v.body),
    onSuccess: () => invalidate(...touched),
  });
  const setStatus = useMutation({
    mutationFn: (v: { id: number; status: PositionStatus }) =>
      positionsApi.setStatus(v.id, v.status),
    onSuccess: () => invalidate(...touched),
  });
  const remove = useMutation({
    mutationFn: (id: number) => positionsApi.remove(id),
    onSuccess: () => invalidate('positions', 'vessel', 'matches'),
  });
  return { create, update, setStatus, remove };
}

/* ---------------- cargoes ---------------- */
export const useCargoes = (filter: CargoFilter) =>
  useQuery({ queryKey: ['cargoes', filter], queryFn: () => cargoesApi.search(filter) });

export const useCargo = (id?: number) =>
  useQuery({
    queryKey: ['cargo', id],
    queryFn: () => cargoesApi.get(id as number),
    enabled: id != null,
  });

export function useCargoMutations() {
  const invalidate = useInvalidator();
  const markDeleted = useMarkDeleted();
  // 'matches' rides along on every write: the match drawers score live cargoes against live
  // positions on each request, so a cargo that moved to FIXED or grew a draft limit changes
  // what that screen should be showing.
  const touched = ['cargoes', 'cargo', 'matches'] as const;
  const create = useMutation({
    mutationFn: (body: CargoRequest) => cargoesApi.create(body),
    onSuccess: () => invalidate(...touched),
  });
  const update = useMutation({
    mutationFn: (v: { id: number; body: CargoRequest }) => cargoesApi.update(v.id, v.body),
    onSuccess: () => invalidate(...touched),
  });
  const setStatus = useMutation({
    mutationFn: (v: { id: number; status: CargoStatus; note?: string }) =>
      cargoesApi.setStatus(v.id, v.status, v.note),
    onSuccess: () => invalidate(...touched),
  });
  const remove = useMutation({
    mutationFn: (id: number) => cargoesApi.remove(id),
    // Not `touched`: that includes 'cargo', which would refetch the id just deleted.
    onSuccess: (_deleted, id) => {
      markDeleted('cargo', id);
      invalidate('cargoes', 'matches');
    },
  });
  return { create, update, setStatus, remove };
}

/* ---------------- vessels ---------------- */
export const useVessels = (filter: VesselFilter) =>
  useQuery({ queryKey: ['vessels', filter], queryFn: () => vesselsApi.search(filter) });

export const useVessel = (id?: number) =>
  useQuery({ queryKey: ['vessel', id], queryFn: () => vesselsApi.get(id!), enabled: id != null });

export function useVesselMutations() {
  const invalidate = useInvalidator();
  const markDeleted = useMarkDeleted();
  // 'company' is included because the company drawer lists a company's fleet from
  // ['company', id, 'vessels'] — writes made there (or any owner change) would
  // otherwise leave that list stale. 'positions' for the same reason: Open fleet draws
  // every row's size, gear and name off the vessel carried on the position, and her record
  // is editable from that screen, so a rename made there has to reach the row it was made on.
  const touched = ['vessels', 'vessel', 'company', 'positions'] as const;
  const create = useMutation({
    mutationFn: (body: VesselRequest) => vesselsApi.create(body),
    onSuccess: () => invalidate(...touched),
  });
  const update = useMutation({
    mutationFn: (v: { id: number; body: VesselRequest }) => vesselsApi.update(v.id, v.body),
    onSuccess: () => invalidate(...touched),
  });
  const remove = useMutation({
    mutationFn: (id: number) => vesselsApi.remove(id),
    // Not `touched`: that includes 'vessel', which would refetch the vessel just deleted.
    onSuccess: (_deleted, id) => {
      markDeleted('vessel', id);
      invalidate('vessels', 'company', 'positions');
    },
  });
  const confirm = useMutation({
    mutationFn: (v: { id: number; confirmed: boolean; body?: ConfirmRequest }) =>
      vesselsApi.confirm(v.id, v.confirmed, v.body),
    onSuccess: () => invalidate('vessels', 'vessel'),
  });
  const ban = useMutation({
    mutationFn: (v: { id: number; banned: boolean }) => vesselsApi.setBanned(v.id, v.banned),
    onSuccess: () => invalidate('vessels', 'vessel', 'company', 'positions'),
  });
  // Attach a company to a vessel as owner / exclusive broker / broker. Touches
  // 'company' too: the change shows up in that company's Vessels tab as well.
  // Former names. 'vessels' is touched as well as 'vessel' because the list rows carry
  // them — a name added here is what makes that ship findable in the search box.
  const addExName = useMutation({
    mutationFn: (v: { id: number; body: VesselExNameRequest }) =>
      vesselsApi.addExName(v.id, v.body),
    onSuccess: () => invalidate('vessels', 'vessel'),
  });
  const removeExName = useMutation({
    mutationFn: (v: { id: number; exNameId: number }) =>
      vesselsApi.removeExName(v.id, v.exNameId),
    onSuccess: () => invalidate('vessels', 'vessel'),
  });
  // The outside source, from her own record. The search itself writes nothing to her, but
  // the row it stores rides on the vessel detail call, so 'vessel' has to be refetched for
  // the card to show what came back.
  const lookup = useMutation({
    mutationFn: (id: number) => vesselsApi.lookup(id),
    onSuccess: () => invalidate('vessel'),
  });
  // Applying does write to her, and to the five columns the lists show - so the full set,
  // the same as an edit. 'positions' because Open fleet draws each row's size and name off
  // the vessel carried on the position.
  const applyLookup = useMutation({
    mutationFn: (v: { id: number; fields: string[] }) =>
      vesselsApi.applyLookup(v.id, v.fields),
    onSuccess: () => invalidate(...touched),
  });
  const setLink = useMutation({
    mutationFn: (v: { vesselId: number; companyId: number; role: VesselCompanyRole }) =>
      vesselsApi.setLink(v.vesselId, v.companyId, v.role),
    onSuccess: () => invalidate(...touched),
  });
  const removeLink = useMutation({
    mutationFn: (v: { vesselId: number; companyId: number }) =>
      vesselsApi.removeLink(v.vesselId, v.companyId),
    onSuccess: () => invalidate(...touched),
  });
  // Link/reassign/unassign a vessel's owner without opening the full edit form.
  // There is no owner-only endpoint, so the untouched fields ride along from the
  // vessel we already hold. ownerId undefined = leave the vessel unassigned.
  const setOwner = useMutation({
    mutationFn: (v: { vessel: VesselResponse; ownerId?: number }) =>
      vesselsApi.update(v.vessel.id, { ...toVesselRequest(v.vessel), ownerId: v.ownerId }),
    onSuccess: () => invalidate(...touched),
  });
  return {
    create, update, remove, confirm, ban, setOwner, setLink, removeLink,
    addExName, removeExName, lookup, applyLookup,
  };
}

/* ---------------- companies ---------------- */
export const useCompanies = (filter: CompanyFilter) =>
  useQuery({ queryKey: ['companies', filter], queryFn: () => companiesApi.search(filter) });

export const useCompany = (id?: number) =>
  useQuery({ queryKey: ['company', id], queryFn: () => companiesApi.get(id!), enabled: id != null });

export const useCompanyContacts = (id?: number) =>
  useQuery({
    queryKey: ['company', id, 'contacts'],
    queryFn: () => companiesApi.contacts(id!),
    enabled: id != null,
  });

export const useCompanyVessels = (id?: number) =>
  useQuery({
    queryKey: ['company', id, 'vessels'],
    queryFn: () => companiesApi.vessels(id!),
    enabled: id != null,
  });

export function useCompanyMutations() {
  const invalidate = useInvalidator();
  const markDeleted = useMarkDeleted();
  const create = useMutation({
    mutationFn: (body: CompanyRequest) => companiesApi.create(body),
    onSuccess: () => invalidate('companies'),
  });
  const update = useMutation({
    mutationFn: (v: { id: number; body: CompanyRequest }) => companiesApi.update(v.id, v.body),
    onSuccess: () => invalidate('companies', 'company'),
  });
  const remove = useMutation({
    mutationFn: (id: number) => companiesApi.remove(id),
    /*
     * Deleting a company takes its people and their contacts with it — people.company_id
     * and contacts.company_id are both ON DELETE CASCADE — and leaves its vessels behind
     * with a null owner. Invalidating 'companies' alone was never enough: the People tab
     * would go on listing people who no longer exist. 'company' is deliberately absent
     * from the list, because markDeleted() has just written this one off and invalidating
     * the prefix would fetch it straight back.
     */
    onSuccess: (_deleted, id) => {
      markDeleted('company', id);
      invalidate('companies', 'people', 'contacts', 'vessels', 'vessel');
    },
  });
  const confirm = useMutation({
    mutationFn: (v: { id: number; confirmed: boolean; body?: ConfirmRequest }) =>
      companiesApi.confirm(v.id, v.confirmed, v.body),
    // 'mailbox' too: the message list marks mail from an unconfirmed company, and the
    // company drawer is opened from it, so confirming there should clear the mark behind it.
    onSuccess: () => invalidate('companies', 'company', 'mailbox'),
  });
  const ban = useMutation({
    mutationFn: (v: { id: number; banned: boolean }) => companiesApi.setBanned(v.id, v.banned),
    onSuccess: () => invalidate('companies', 'company'),
  });
  return { create, update, remove, confirm, ban };
}

/* ---------------- people ---------------- */
export const usePeople = (companyId?: number, name?: string) =>
  useQuery({
    queryKey: ['people', companyId ?? null, name ?? null],
    queryFn: () => peopleApi.list(companyId, name),
  });

export const usePeopleSearch = (filter: PeopleFilter) =>
  useQuery({ queryKey: ['people', 'search', filter], queryFn: () => peopleApi.search(filter) });

export const usePerson = (id?: number) =>
  useQuery({ queryKey: ['person', id], queryFn: () => peopleApi.get(id!), enabled: id != null });

/** A person's own emails/phones — powers the person drawer. */
export const usePersonContacts = (personId?: number) =>
  useQuery({
    // Keyed under 'contacts' so the contact mutations' invalidation reaches it.
    queryKey: ['contacts', 'of-person', personId],
    // One person never has enough contacts to page; size keeps it to a single request.
    queryFn: () => contactsApi.search({ personId, size: 200 }),
    enabled: personId != null,
  });

export function usePersonMutations() {
  const invalidate = useInvalidator();
  const markDeleted = useMarkDeleted();
  // Contact rows embed the person's name/greeting, and the company + vessel drawers
  // render those rows from their own query keys — so a person edit has to invalidate
  // more than 'people' or the drawer keeps showing the old name.
  const touched = ['people', 'person', 'contacts', 'company', 'vessel'] as const;
  const create = useMutation({
    mutationFn: (body: PersonRequest) => peopleApi.create(body),
    onSuccess: () => invalidate(...touched),
  });
  const update = useMutation({
    mutationFn: (v: { id: number; body: PersonRequest }) => peopleApi.update(v.id, v.body),
    onSuccess: () => invalidate(...touched),
  });
  const remove = useMutation({
    mutationFn: (id: number) => peopleApi.remove(id),
    // Not `touched`: that includes 'person', which would refetch the person just deleted
    // and 404 into the notification tray while their drawer is still closing.
    onSuccess: (_deleted, id) => {
      markDeleted('person', id);
      invalidate('people', 'contacts', 'company', 'vessel');
    },
  });
  // Also invalidates the circulation lists: flagging somebody changes which rows a list
  // will actually send to, and the lists page reads that off the server.
  const setHasLeft = useMutation({
    mutationFn: (v: { id: number; hasLeft: boolean }) => peopleApi.setHasLeft(v.id, v.hasLeft),
    onSuccess: () => invalidate(...touched, 'circulation-lists'),
  });
  return { create, update, remove, setHasLeft };
}

/* ---------------- contacts ---------------- */
// No flat contact list hook: contacts are reached through their person
// (usePeopleSearch / usePersonContacts) since the Contacts tab was merged into People.

export function useContactMutations() {
  const invalidate = useInvalidator();
  // The company drawer reads contacts from ['company', id, 'contacts'] and the vessel
  // drawer from ['vessel', id] — neither is matched by invalidating 'contacts' alone, so
  // an edit made inside a drawer would leave the drawer showing the old value. 'companies'
  // is included because adding/removing an email can flip the no-working-email label.
  const touched = ['contacts', 'company', 'companies', 'vessel'] as const;
  const create = useMutation({
    mutationFn: (body: ContactRequest) => contactsApi.create(body),
    onSuccess: () => invalidate(...touched),
  });
  const update = useMutation({
    mutationFn: (v: { id: number; body: ContactRequest }) => contactsApi.update(v.id, v.body),
    onSuccess: () => invalidate(...touched),
  });
  const remove = useMutation({
    mutationFn: (id: number) => contactsApi.remove(id),
    onSuccess: () => invalidate(...touched),
  });
  // Moving a contact between people also changes who the People tab groups it under, and
  // 'people' is not in `touched` — a move without this leaves the row under its old owner.
  const assign = useMutation({
    mutationFn: (v: { id: number; personId?: number; companyId?: number }) =>
      contactsApi.assign(v.id, v.personId, v.companyId),
    onSuccess: () => invalidate(...touched, 'people', 'person'),
  });
  const confirm = useMutation({
    mutationFn: (v: { id: number; confirmed: boolean; body?: ConfirmRequest }) =>
      contactsApi.confirm(v.id, v.confirmed, v.body),
    onSuccess: () => invalidate('contacts', 'company', 'vessel'),
  });
  const ban = useMutation({
    mutationFn: (v: { id: number; banned: boolean }) => contactsApi.setBanned(v.id, v.banned),
    onSuccess: () => invalidate('contacts', 'company', 'vessel'),
  });
  // Promoting demotes the company's previous main, so the whole company must be refetched.
  const setMain = useMutation({
    mutationFn: (v: { id: number; main: boolean }) => contactsApi.setMain(v.id, v.main),
    onSuccess: () => invalidate('contacts', 'company', 'vessel'),
  });
  // Nothing is demoted, so only the contact's own views need refreshing.
  const setCirc = useMutation({
    mutationFn: (v: { id: number; circ: boolean }) => contactsApi.setCirc(v.id, v.circ),
    onSuccess: () => invalidate('contacts', 'company', 'vessel'),
  });
  // Setting this clears circ on the server, so the contact's own views must refetch to
  // pick up both flags rather than only the one that was clicked.
  const setNoCirc = useMutation({
    mutationFn: (v: { id: number; noCirc: boolean }) => contactsApi.setNoCirc(v.id, v.noCirc),
    onSuccess: () => invalidate('contacts', 'company', 'vessel'),
  });
  // Flipping this can change the company's "no working email" label, so refresh companies too.
  const setWorking = useMutation({
    mutationFn: (v: { id: number; working: boolean }) => contactsApi.setWorking(v.id, v.working),
    onSuccess: () => invalidate(...touched),
  });
  // Affects nothing but the row itself — no list is collected by WhatsApp. 'people' is in
  // the list because the People tab renders its expanded contact rows straight out of the
  // people search response, so invalidating 'contacts' alone leaves the button it was just
  // clicked on still showing the old state.
  const setHasWhatsapp = useMutation({
    mutationFn: (v: { id: number; hasWhatsapp: boolean }) =>
      contactsApi.setHasWhatsapp(v.id, v.hasWhatsapp),
    onSuccess: () => invalidate('contacts', 'company', 'vessel', 'people'),
  });
  return {
    create, update, remove, assign, confirm, ban,
    setMain, setCirc, setNoCirc, setWorking, setHasWhatsapp,
  };
}

// ---- change log ------------------------------------------------------------------

export function useDataChanges(filter: DataChangeFilter, enabled = true) {
  return useQuery({
    queryKey: ['data-changes', filter],
    queryFn: () => dataChangesApi.search(filter),
    enabled,
  });
}

export function useChangeEntityTypes() {
  return useQuery({
    queryKey: ['data-changes', 'entity-types'],
    queryFn: dataChangesApi.entityTypes,
    ...LOOKUP_OPTS,
  });
}

export function useChangeUsers() {
  return useQuery({ queryKey: ['data-changes', 'users'], queryFn: dataChangesApi.users });
}

export function useDataChangeMutations() {
  const invalidate = useInvalidator();
  // A revert can land on any audited entity, and this hook has no way to know which from
  // the id alone — the answer is in the log entry, on the server. Refreshing everything
  // that could be showing the reverted record is cheaper than teaching the client to work
  // it out, and a revert is a rare, deliberate click rather than something in a hot path.
  const revert = useMutation({
    mutationFn: (id: number) => dataChangesApi.revert(id),
    onSuccess: () =>
      invalidate('data-changes', 'companies', 'company', 'people', 'person',
        'contacts', 'vessels', 'vessel', 'circulation-lists'),
  });
  return { revert };
}

/**
 * What went out today, by route. One hook for the three screens that print it (Circulars,
 * Mailbox, Settings), so they share one cached answer and can never quote different totals for
 * the same day. `poll` refetches every minute, for a screen read to decide whether there is room
 * to send.
 */
export const useSendingToday = (options?: { poll?: boolean }) =>
  useQuery({
    queryKey: ['circulations', 'today'],
    queryFn: circulationsApi.today,
    refetchInterval: options?.poll ? 60_000 : false,
  });

/** How circulars and replies are sent here, and what is missing. Shared by Circulars and both composers. */
export const useCampaignConfig = () =>
  useQuery({ queryKey: ['campaign', 'config'], queryFn: campaignsApi.config });

/** The placeholder list a circular or reply can merge in. Shared by Circulars, Reach out and Reply. */
export const useCampaignPlaceholders = () =>
  useQuery({
    queryKey: ['campaign', 'placeholders'],
    queryFn: campaignsApi.placeholders,
    staleTime: 1000 * 60 * 30,
  });

/** Whether a campaign run is going, and its progress. Shared by Circulars and History. */
export const useCampaignStatus = () =>
  useQuery({ queryKey: ['campaign', 'status'], queryFn: campaignsApi.status });

/** The saved email footers. Shared by Circulars, the footer manager and the mailbox send route. */
export const useEmailFooters = (enabled = true) =>
  useQuery({ queryKey: ['email-footers'], queryFn: emailFootersApi.list, enabled });

/** The desks (tenants). Shared by the Tenants and Users admin pages. */
export const useTenants = (enabled = true) =>
  useQuery({ queryKey: ['admin', 'tenants'], queryFn: tenantsApi.list, enabled });
