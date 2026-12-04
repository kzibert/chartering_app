import {
  Alert,
  Button,
  Card,
  Descriptions,
  Space,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import VesselSelect from '../../components/VesselSelect';
import FromTheWeb from './FromTheWeb';
import type {
  IntakeItemResponse,
  IntakeSuggestion,
} from '../../api/intake';
import { particular } from './VesselFieldsBody';

/**
 * A hull nothing on file answers to.
 *
 * The suggestions are the third matching tier, and they carry their evidence: IMO and name
 * are exact enough to file a position on, particulars are not — two 28,000-tonners built in
 * 2003 are two ships — so this offers rather than decides. Linking to one also remembers the
 * name the email used, which is what stops the next circular asking the same question.
 */
export function NewVesselBody({
  item,
  linkTo,
  onLink,
  onOpenVessel,
  editable,
}: {
  item: IntakeItemResponse;
  linkTo?: number;
  onLink: (id?: number) => void;
  /** One suggested hull's whole record, over this drawer. */
  onOpenVessel: (id?: number) => void;
  editable: boolean;
}) {
  const v = (item.payload?.vessel ?? {}) as Record<string, unknown>;
  // The hydrated shortlist where the server sent one, the payload's bare names where it did
  // not. The fallback is not dead code: an item raised before the payload was joined to the
  // fleet still reviews, with its name, its IMO and the reason it was offered — which is the
  // list this screen showed for its first year.
  const suggestions = item.suggestions ?? item.payload?.suggestions ?? [];
  const show = (key: string) => {
    const value = v[key];
    return value === null || value === undefined || value === '' ? '—' : String(value);
  };

  return (
    <>
      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
        message={`Nothing on file matched ${item.payload?.searchedBy ?? 'this vessel'}.`}
        description="Create her from what the email said, or point this position at a ship already on file — which is also the answer when she has simply been renamed."
      />

      <FromTheWeb item={item} />

      <Descriptions size="small" column={2} bordered style={{ marginBottom: 16 }}>
        <Descriptions.Item label="Name">{show('name')}</Descriptions.Item>
        <Descriptions.Item label="IMO">{show('imo')}</Descriptions.Item>
        <Descriptions.Item label="DWT">{show('dwt')}</Descriptions.Item>
        <Descriptions.Item label="DWCC">{show('dwcc')}</Descriptions.Item>
        <Descriptions.Item label="Built">{show('built')}</Descriptions.Item>
        <Descriptions.Item label="Draft">{show('draft')}</Descriptions.Item>
        <Descriptions.Item label="Gear">{show('gearDescription')}</Descriptions.Item>
        <Descriptions.Item label="Flag">{show('flag')}</Descriptions.Item>
        <Descriptions.Item label="Opens" span={2}>
          {[show('openPort'), show('openArea'), show('openText')]
            .filter((s) => s !== '—')
            .join(' · ') || '—'}
        </Descriptions.Item>
      </Descriptions>

      {suggestions.length > 0 && (
        <>
          <Typography.Title level={5} style={{ marginBottom: 4 }}>
            Could she be one of these?
          </Typography.Title>
          <Typography.Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
            Each name opens her record — her positions, her former names and who is on her,
            which is usually what settles it. The button points this email&rsquo;s position at
            her instead of creating a ship.
          </Typography.Paragraph>
          <Space direction="vertical" size={8} style={{ width: '100%', marginBottom: 12 }}>
            {suggestions.map((s) => (
              <SuggestionCard
                key={s.vesselId}
                suggestion={s}
                selected={linkTo === s.vesselId}
                editable={editable}
                hydrated={item.suggestions != null}
                onToggle={() => onLink(linkTo === s.vesselId ? undefined : s.vesselId)}
                onOpen={() => onOpenVessel(s.vesselId)}
              />
            ))}
          </Space>
        </>
      )}

      {editable && (
        <>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Or find her yourself — the search covers former names too:
          </Typography.Text>
          <div style={{ marginTop: 6 }}>
            <VesselSelect value={linkTo} onChange={onLink} allowClear />
          </div>
        </>
      )}
    </>
  );
}

/**
 * One hull on the shortlist, with enough of her record to answer "is that her".
 *
 * <b>The old row was a name and a reason, and a name is not something a broker can decide
 * on.</b> The reason said "DWT 6,977 against 6,950, built 2003" — the two facts the scorer
 * happened to weigh — and left out the ones a person actually recognises a ship by: who owns
 * her, what she is, what she used to be called. Deciding meant leaving the review for the
 * vessel screen and coming back, five times over, which is how a shortlist ends up being
 * answered by creating the ship instead.
 *
 * So the card carries her particulars, her owner and her former names, and her name opens the
 * whole record over this drawer — the same move the matched-vessel block above makes, and for
 * the same reason: her positions and who works her are a screen, not three numbers.
 *
 * <b>Reading and choosing are two separate controls, deliberately.</b> The name reads; the
 * button writes, in the sense that it is what the footer will act on. One control doing both
 * would mean a click meant to check a ship silently aimed this email’s position at her.
 */
function SuggestionCard({
  suggestion,
  selected,
  editable,
  hydrated,
  onToggle,
  onOpen,
}: {
  suggestion: IntakeSuggestion;
  selected: boolean;
  editable: boolean;
  /**
   * Whether the server joined this shortlist to the fleet. False for an item raised by an
   * older build, where a missing record means "not sent" rather than "not there" — and saying
   * the wrong one of those would either invent a deleted ship or offer a link that 404s.
   */
  hydrated: boolean;
  onToggle: () => void;
  onOpen: () => void;
}) {
  const v = suggestion.vessel;
  const gone = hydrated && v == null;
  // What a list says when it quotes her gear: the words, where a list has given them, and
  // otherwise the bare fact. "Gear: yes" answers a question nobody asked in those terms.
  const gear =
    v?.gearDescription ?? (v?.geared == null ? undefined : v.geared ? 'geared' : 'gearless');

  const rows = v
    ? [
        { key: 'dwt', label: 'DWT', children: particular(v.deadweightTonnage, 't') },
        { key: 'dwcc', label: 'DWCC', children: particular(v.deadweightCargoCapacity, 't') },
        { key: 'draft', label: 'Draft', children: particular(v.maximumDraft, 'm') },
        { key: 'built', label: 'Built', children: particular(v.yearBuilt) },
        { key: 'type', label: 'Type', children: particular(v.vesselType) },
        { key: 'flag', label: 'Flag', children: particular(v.flag) },
        { key: 'gear', label: 'Gear', children: particular(gear) },
      ]
    : [];

  return (
    <Card size="small" style={{ width: '100%' }}>
      <Space direction="vertical" size={6} style={{ width: '100%' }}>
        {/* A plain flex row rather than an antd Space: a Space is sized by its own items,
            so justifying against the card's width inside one is the same mistake index.css
            warns about for control widths. */}
        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            gap: 8,
            alignItems: 'center',
            justifyContent: 'space-between',
          }}
        >
          <Space wrap size={8} align="center">
            <Typography.Link strong style={{ fontSize: 15 }} onClick={onOpen}>
              {v?.name ?? suggestion.name ?? '—'}
            </Typography.Link>
            {(v?.imoNumber ?? suggestion.imoNumber) ? (
              <Tag>IMO {v?.imoNumber ?? suggestion.imoNumber}</Tag>
            ) : (
              <Tooltip title="No IMO on this record either, so nothing but her particulars can confirm this is the same hull.">
                <Tag color="default">no IMO on file</Tag>
              </Tooltip>
            )}
            {gone && (
              <Tooltip title="She was on file when this email was read and has been deleted since. Nothing can be linked to her; the row is kept so the shortlist still explains itself.">
                <Tag color="red">no longer on file</Tag>
              </Tooltip>
            )}
          </Space>
          <Button
            size="small"
            type={selected ? 'primary' : 'default'}
            disabled={!editable || gone}
            onClick={onToggle}
          >
            {selected ? 'Linking to her' : 'Link to her'}
          </Button>
        </div>

        {/* Who owns her, which is the fact a broker recognises a ship by before any figure. */}
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          Owner: {v?.ownerName ?? '—'}
        </Typography.Text>

        {/* The whole reason this queue exists: a hull already on file under the name she
            carried three owners ago. Printed rather than left to the record screen, because
            it is the evidence for the case the shortlist was built to catch. */}
        {v?.exNames && v.exNames.length > 0 && (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Formerly: {v.exNames.map((e) => e.name).join(', ')}
          </Typography.Text>
        )}

        {rows.length > 0 && (
          <Descriptions size="small" column={{ xs: 1, sm: 2, md: 3 }} items={rows} />
        )}

        {suggestion.reason && (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Offered because: {suggestion.reason}
          </Typography.Text>
        )}
      </Space>
    </Card>
  );
}
