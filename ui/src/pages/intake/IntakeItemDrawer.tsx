import { useEffect, useMemo, useState } from 'react';
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Popconfirm,
  Space,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd';
import { MailOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useIntakeItem, useIntakeMutations } from '../../intake/store';
import CompanyDrawer from '../companies/CompanyDrawer';
import VesselDrawer from '../vessels/VesselDrawer';
import OriginalEmail from '../../components/OriginalEmail';
import CreateHerModal from './CreateHerModal';
import { ROLE_WORDS } from './capacities';
import { MINOR_HINT, kindMeta } from './labels';
import { correctionsFrom } from './corrections';
import type {
  FieldDiff,
  IntakeAction,
  IntakeItemResponse,
} from '../../api/intake';
import { VesselFieldsBody } from './VesselFieldsBody';
import { NewVesselBody } from './NewVesselBody';
import { CargoMergeBody } from './CargoMergeBody';
import { CompanyDetailsBody } from './CompanyDetailsBody';

interface Props {
  itemId?: number;
  onClose: () => void;
}

/**
 * One question, answered.
 *
 * <b>This is the screen the feature was asked for</b>, and its shape is the argument: what
 * the database holds, beside what the email said, one row per field, with a tick against
 * each. Accept all is one button because that is the common answer — a broker's own list is
 * usually righter than a record nobody has touched since the ship was bought — and the
 * per-field ticks are there for the case that makes the whole screen necessary, which is the
 * one figure in an otherwise good reading that is plainly wrong.
 *
 * Three buttons rather than two, and the middle one is not a rejection: on a new vessel it
 * links the position to a hull already on file, and on a duplicate cargo it keeps the cargo
 * as a row of its own. Both of those write. Only Discard writes nothing.
 */
export default function IntakeItemDrawer({ itemId, onClose }: Props) {
  const query = useIntakeItem(itemId);
  const { resolve, applyLookup, linkSender } = useIntakeMutations();
  const item = query.data;

  const diffs = useMemo<FieldDiff[]>(() => {
    if (!item) return [];
    return (item.kind === 'VESSEL_FIELDS' ? item.payload?.diffs : undefined) ?? [];
  }, [item]);

  const [chosen, setChosen] = useState<string[]>([]);
  // What the reviewer typed in place of the email's value, by field. Empty means "use what the
  // email said" - the common answer, and the one that must stay a single click.
  const [edits, setEdits] = useState<Record<string, string>>({});
  const [linkTo, setLinkTo] = useState<number>();
  const [emailOpen, setEmailOpen] = useState(false);
  // The company the sender resolved to, opened over this drawer rather than navigated to:
  // leaving the review to look a firm up would lose the half-made decision on this screen.
  const [companyId, setCompanyId] = useState<number>();
  // And her own record, for the same reason. The block above the table shows the particulars
  // that are in dispute; deciding whether this is even the right ship often needs the rest of
  // them - her positions, her former names, who is on her - and that is a whole screen.
  // The id rather than a flag, because a NEW_VESSEL item has no one ship: its shortlist offers
  // several, and the question a reader has about each of them is the same one.
  const [vesselOpen, setVesselOpen] = useState<number>();
  // The web card's ticks, held here so one button can answer both halves of the screen.
  // Still two writes with two change sets - see FromTheWeb for why that must not change.
  const [webChosen, setWebChosen] = useState<string[]>([]);
  // "Not this ship - create her" asks one question before it writes, so it is a modal rather
  // than a Popconfirm: the hull it creates has nobody on her, and the firm that sent the list
  // is usually the answer to who works her. See CreateHerModal.
  const [createHerOpen, setCreateHerOpen] = useState(false);

  // Everything ticked when the drawer opens: the common answer is "the list is right", and a
  // screen that starts with nothing selected makes the common answer the most clicking.
  // Except the minor rows, where the common answer is the other one - a rounding, a value
  // already decided, a record other firms confirm - so the record keeps them unless ticked.
  useEffect(() => {
    setChosen(diffs.filter((d) => !d.minor).map((d) => d.field));
    // Cleared with the rows, not merged into them: the rows are recomputed against her record
    // every time the drawer opens, and a correction held over from a figure that is no longer
    // in dispute would be written against a row nobody is looking at.
    setEdits({});
  }, [diffs]);

  useEffect(() => {
    setLinkTo(undefined);
    setVesselOpen(undefined);
    setEdits({});
  }, [itemId]);

  if (!itemId) return null;

  const pending = item?.status === 'PENDING';

  /** Web figures the card is offering and this vessel could take, if any are ticked. */
  const webPending =
    item?.kind === 'VESSEL_FIELDS' && item.lookup?.status === 'OK' && item.payload?.vesselId
      ? webChosen.filter((f) => (item.lookup?.proposals ?? []).some((p) => p.field === f))
      : [];

  /**
   * @param senderRole only meaningful with ALTERNATIVE on a VESSEL_FIELDS item, where the
   *   answer creates a brand-new hull with nobody on her. Absent means attach nobody.
   */
  const answer = (action: IntakeAction, senderRole?: string) => {
    if (!item) return;
    if (item.kind === 'NEW_VESSEL' && action === 'ALTERNATIVE' && linkTo == null) {
      message.warning('Choose the vessel this position belongs to.');
      return;
    }
    if (
      item.kind === 'VESSEL_FIELDS' &&
      action === 'ACCEPT' &&
      chosen.length === 0 &&
      webPending.length === 0
    ) {
      message.warning('Tick at least one field, or use Keep what we have.');
      return;
    }

    const answerItem = () =>
      resolve.mutate(
        {
          id: item.id,
          body: {
            action,
            fields: item.kind === 'VESSEL_FIELDS' ? chosen : undefined,
            // Only what actually differs from what the email said, and only for rows being
            // accepted: a correction on an unticked row would be a write nobody asked for.
            corrections:
              item.kind === 'VESSEL_FIELDS' ? correctionsFrom(diffs, chosen, edits) : undefined,
            vesselId: item.kind === 'NEW_VESSEL' ? linkTo : undefined,
          },
        },
        {
          onSuccess: (updated) => {
            // Her record exists as of this line, so the sender can be attached to it. A
            // second write with its own change set, the same split the web figures keep —
            // and it has to happen before the drawer closes, because the item id is the
            // only handle the link endpoint takes.
            if (senderRole) {
              linkSender.mutate(
                { id: item.id, body: { role: senderRole } },
                {
                  onSuccess: () => {
                    message.success(
                      `${updated.resolutionNote || 'Created her.'} ${item.senderCompanyName} attached as ${
                        ROLE_WORDS[senderRole] ?? senderRole
                      }.`,
                    );
                    onClose();
                  },
                  // The ship was created either way, and saying so is the whole point: a
                  // failure here must not read as "nothing happened", or the next click
                  // creates her a second time.
                  onError: () => {
                    message.warning(
                      `${updated.resolutionNote || 'Created her.'} The company could not be attached — do it on her own record.`,
                    );
                    onClose();
                  },
                },
              );
              return;
            }
            message.success(updated.resolutionNote || 'Done.');
            onClose();
          },
        },
      );

    // The web's figures first, then the email's, each as its own write with its own change
    // set - so the History tab still says which column came off a public page and which came
    // out of a broker's mail. Where both name a field the email wins, being the later write
    // and the more specific decision. Only on ACCEPT: the other two answers are not a
    // statement about the web's figures at all, and applying them would be inventing one.
    if (action === 'ACCEPT' && webPending.length > 0) {
      applyLookup.mutate(
        { id: item.id, body: { fields: webPending, vesselId: item.payload?.vesselId } },
        {
          onSuccess: answerItem,
          onError: () =>
            message.error(
              'The web figures could not be written, so nothing else was either. Untick them to answer the email on its own.',
            ),
        },
      );
      return;
    }
    answerItem();
  };

  return (
    <Drawer
      open
      width={720}
      onClose={onClose}
      title={
        item ? (
          <Space size={8} wrap>
            <Tag color={kindMeta(item.kind).colour}>{kindMeta(item.kind).label}</Tag>
            <span>{item.subjectLabel || '—'}</span>
            {item.minor && (
              <Tooltip title={MINOR_HINT}>
                <Tag>minor</Tag>
              </Tooltip>
            )}
          </Space>
        ) : (
          'Loading…'
        )
      }
      extra={
        item?.mailMessageId || item?.feedItemId ? (
          <Tooltip title="What the model actually read. The only thing that settles whether a figure on this screen is right.">
            <Button size="small" icon={<MailOutlined />} onClick={() => setEmailOpen(true)}>
              {item.sourceKind === 'WEB' && (item.sources?.length ?? 0) <= 1
                ? 'Original post'
                : 'Original email'}
              {(item.sources?.length ?? 0) > 1 ? `s (${item.sources!.length})` : ''}
            </Button>
          </Tooltip>
        ) : undefined
      }
      footer={
        item && pending ? (
          <Footer
            item={item}
            busy={resolve.isPending || applyLookup.isPending}
            fromWeb={webPending.length}
            onCreateHer={() => setCreateHerOpen(true)}
            onAnswer={answer}
          />
        ) : undefined
      }
      loading={query.isLoading}
    >
      {item && (
        <>
          <SourceEmail item={item} onOpenCompany={setCompanyId} />

          {!pending && (
            <Alert
              type="success"
              showIcon
              style={{ marginBottom: 16 }}
              message={item.status === 'ACCEPTED' ? 'Answered' : 'Discarded'}
              description={
                <>
                  {item.resolutionNote}
                  {item.resolvedAt && (
                    <>
                      <br />
                      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                        {dayjs(item.resolvedAt).format('D MMM YYYY HH:mm')}
                        {item.resolvedBy ? ` · ${item.resolvedBy}` : ''}
                      </Typography.Text>
                    </>
                  )}
                </>
              }
            />
          )}

          {item.payload == null ? (
            <Alert
              type="warning"
              showIcon
              message="This item was raised by an older version and can no longer be applied."
              description="Discard it and read the email again from the log."
            />
          ) : item.kind === 'VESSEL_FIELDS' ? (
            <VesselFieldsBody
              item={item}
              diffs={diffs}
              chosen={chosen}
              onChange={setChosen}
              edits={edits}
              onEdit={(field, value) =>
                setEdits((held) => ({ ...held, [field]: value }))
              }
              editable={pending}
              onOpenCompany={setCompanyId}
              onOpenVessel={() => setVesselOpen(item.payload?.vesselId)}
              webChosen={webChosen}
              onWebChange={setWebChosen}
            />
          ) : item.kind === 'NEW_VESSEL' ? (
            <NewVesselBody
              item={item}
              linkTo={linkTo}
              onLink={setLinkTo}
              onOpenVessel={setVesselOpen}
              editable={pending}
            />
          ) : item.kind === 'CARGO_MERGE' ? (
            <CargoMergeBody item={item} />
          ) : (
            <CompanyDetailsBody
              item={item}
              editable={pending}
              onDone={onClose}
              onOpenCompany={setCompanyId}
            />
          )}

          {/* Every arrival behind the item, not just the one that raised it first: the same
              hull reaching the queue twice is one question, and settling a disagreement
              between two brokers is reading what each of them actually wrote. */}
          <OriginalEmail
            mailMessageId={item.mailMessageId}
            feedItemId={item.feedItemId}
            sources={(item.sources ?? []).map((s) => ({
              mailMessageId: s.mailMessageId,
              feedItemId: s.feedItemId,
              label: s.senderCompanyName ?? s.fromName ?? s.fromAddress ?? s.feedSourceName,
              when: s.receivedAt,
              current: s.current,
            }))}
            open={emailOpen}
            onClose={() => setEmailOpen(false)}
          />
          {/* Read-only from here: this drawer is open to answer a question about a ship,
              and editing a company underneath it would be two half-finished jobs at once.
              Omitting onEdit hides the Edit button rather than leaving a dead one. */}
          <CompanyDrawer companyId={companyId} onClose={() => setCompanyId(undefined)} />
          {/* Read-only, like the company drawer above it and for the same reason: this
              drawer is open to answer a question about a ship, and editing her underneath
              the answer would be two half-finished jobs at once. Omitting onEdit hides the
              Edit button rather than leaving a dead one. */}
          <VesselDrawer
            vesselId={vesselOpen}
            onClose={() => setVesselOpen(undefined)}
            onEdit={() => undefined}
          />
          {/* The capacity question, asked while creating her rather than left to a card the
              drawer is about to close over. */}
          <CreateHerModal
            open={createHerOpen}
            busy={resolve.isPending || linkSender.isPending}
            senderCompanyName={item.senderCompanyName}
            matchedVesselName={item.subjectLabel}
            onCancel={() => setCreateHerOpen(false)}
            onConfirm={(role) => {
              setCreateHerOpen(false);
              answer('ALTERNATIVE', role);
            }}
          />
        </>
      )}
    </Drawer>
  );
}

/** Which email this came out of. A question about the market, not about a spreadsheet. */
function SourceEmail({
  item,
  onOpenCompany,
}: {
  item: IntakeItemResponse;
  onOpenCompany: (id: number) => void;
}) {
  return (
    <Descriptions size="small" column={1} style={{ marginBottom: 16 }}>
      <Descriptions.Item label="From">
        <Space size={6} wrap>
          <span>
            {item.fromName ? `${item.fromName} <${item.fromAddress}>` : item.fromAddress || '—'}
          </span>
          {item.senderCompanyId && (
            <Typography.Link onClick={() => onOpenCompany(item.senderCompanyId!)}>
              {item.senderCompanyName}
            </Typography.Link>
          )}
        </Space>
      </Descriptions.Item>
      <Descriptions.Item label="Subject">{item.mailSubject || '(no subject)'}</Descriptions.Item>
      <Descriptions.Item label="Arrived">
        {item.receivedAt ? dayjs(item.receivedAt).format('D MMM YYYY HH:mm') : '—'}
      </Descriptions.Item>
    </Descriptions>
  );
}

/** The three answers, worded per kind so no button says "accept" without saying to what. */
function Footer({
  item,
  busy,
  fromWeb,
  onAnswer,
  onCreateHer,
}: {
  item: IntakeItemResponse;
  busy: boolean;
  /** How many web figures are ticked, so the button can say what it is about to do. */
  fromWeb: number;
  onAnswer: (action: IntakeAction) => void;
  /** VESSEL_FIELDS only: opens the modal that asks the capacity before creating her. */
  onCreateHer: () => void;
}) {
  const words: Record<string, { accept: string; alternative: string; discard: string }> = {
    NEW_VESSEL: {
      accept: 'Create the vessel',
      alternative: 'Link to the chosen ship',
      discard: 'Discard',
    },
    VESSEL_FIELDS: {
      accept: 'Update the ticked fields',
      // Exact matching is not the same as right: a name is re-used when an owner scraps a
      // ship and gives it to the next one, and a former-name hit comes back called something
      // else entirely. Until this button existed, noticing that the two sets of particulars
      // describe two different vessels left only two answers - write the figures onto the
      // wrong hull, or discard the reading - and both lose the ship the email was about.
      alternative: 'Not this ship — create her',
      discard: 'Keep what we have',
    },
    CARGO_MERGE: {
      accept: 'Merge',
      alternative: 'Keep separate',
      discard: 'Discard',
    },
    COMPANY_DETAILS: {
      // Saving is the card's own button, which is the only one that knows what is ticked.
      accept: '',
      alternative: '',
      discard: 'Not these details',
    },
  };
  const w = words[item.kind];

  // A company question is a form rather than a table of ticks, so the footer carries only the
  // refusal. Kept there rather than moved into the card because refusing is the same act on
  // every kind, and because it is what stops this signature being raised again next Monday.
  if (item.kind === 'COMPANY_DETAILS') {
    return (
      <Popconfirm
        title={w.discard}
        description="Nothing will be written, and this signature will not be raised again unless it changes."
        onConfirm={() => onAnswer('DISCARD')}
        okText="Yes"
        cancelText="No"
      >
        <Button danger loading={busy}>
          {w.discard}
        </Button>
      </Popconfirm>
    );
  }

  return (
    <Space wrap>
      <Tooltip
        title={
          fromWeb > 0
            ? `Writes the ${fromWeb} ticked web figure(s) and then the ticked email fields — two changes, each recorded against where it came from.`
            : undefined
        }
      >
        <Button type="primary" loading={busy} onClick={() => onAnswer('ACCEPT')}>
          {w.accept}
          {fromWeb > 0 ? ` + ${fromWeb} from the web` : ''}
        </Button>
      </Tooltip>
      {/* On a VESSEL_FIELDS item this opens a modal rather than a Popconfirm, because
          creating her raises a question a confirmation cannot hold: the new hull has nobody
          on her, and in what capacity the sending firm works her is a choice. See
          CreateHerModal. */}
      {w.alternative && (
        <Button
          loading={busy}
          onClick={() => (item.kind === 'VESSEL_FIELDS' ? onCreateHer() : onAnswer('ALTERNATIVE'))}
        >
          {w.alternative}
        </Button>
      )}
      <Popconfirm
        title={w.discard}
        description="Nothing will be written. The email stays in the log."
        onConfirm={() => onAnswer('DISCARD')}
        okText="Yes"
        cancelText="No"
      >
        <Button danger={item.kind !== 'VESSEL_FIELDS'} loading={busy}>
          {w.discard}
        </Button>
      </Popconfirm>
    </Space>
  );
}
