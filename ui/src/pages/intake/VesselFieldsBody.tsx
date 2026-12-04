import {
  Alert,
  Card,
  Descriptions,
  Divider,
  Empty,
  Input,
  Segmented,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import { useVessel } from '../../api/hooks';
import FromTheWeb from './FromTheWeb';
import LinkSender from './LinkSender';
import { isCapacityField, otherReading, readAs } from './corrections';
import type {
  FieldDiff,
  IntakeItemResponse,
} from '../../api/intake';
import type { VesselResponse } from '../../api/types';

/**
 * On file, against what the email said.
 *
 * Only the disagreements are ticked: the fields that were empty have already been written,
 * because filling a blank column destroys nothing and stopping to ask about each would put
 * thousands of items in a queue whose every answer is yes. They are listed underneath so the
 * screen accounts for everything the email said rather than showing three conflicts and
 * silently having changed five other columns.
 */
export function VesselFieldsBody({
  item,
  diffs,
  chosen,
  onChange,
  edits,
  onEdit,
  editable,
  onOpenCompany,
  onOpenVessel,
  webChosen,
  onWebChange,
}: {
  item: IntakeItemResponse;
  diffs: FieldDiff[];
  chosen: string[];
  onChange: (fields: string[]) => void;
  edits: Record<string, string>;
  onEdit: (field: string, value: string) => void;
  editable: boolean;
  onOpenCompany: (id: number) => void;
  onOpenVessel: () => void;
  webChosen: string[];
  onWebChange: (fields: string[]) => void;
}) {
  const filled = item.payload?.filled ?? [];
  // The email's own description of the hull, shown and never offered: the record holds one of
  // the type categories, and a broker's wording is not one. Change it on her record if it is wrong.
  const typeAsWritten = (item.payload as { vessel?: { vesselType?: string } } | undefined)?.vessel
    ?.vesselType;
  const renamed = diffs.some((d) => d.field === 'name');
  // Live, not the snapshot taken when the item was raised: this is about to overwrite what
  // is on file now, so what is on file now is what should be on screen.
  const { data: detail } = useVessel(item.payload?.vesselId);
  const vessel = detail?.vessel;
  const disputed = new Set(diffs.map((d) => d.field));

  return (
    <>
      <OnFile
        vessel={vessel}
        owner={detail?.owner?.name}
        matchedBy={item.payload?.matchedBy}
        disputed={disputed}
        onOpenVessel={onOpenVessel}
      />

      <FromTheWeb
        item={item}
        vesselId={item.payload?.vesselId}
        chosen={webChosen}
        onChange={onWebChange}
      />

      <LinkSender
        item={item}
        ownerId={vessel?.ownerId}
        ownerName={vessel?.ownerName}
        links={detail?.links}
        onOpenCompany={onOpenCompany}
        onOpenVessel={onOpenVessel}
      />

      {renamed && (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 12 }}
          message="This looks like a rename"
          description="She was matched by IMO and the email calls her something else. Accepting the name change files the name she is losing as a former name, so the older position lists still find her."
        />
      )}

      <Table<FieldDiff>
        rowKey={(d) => d.field}
        size="small"
        pagination={false}
        dataSource={diffs}
        locale={{ emptyText: <Empty description="Nothing disagrees." /> }}
        rowSelection={
          editable
            ? {
                selectedRowKeys: chosen,
                onChange: (keys) => onChange(keys as string[]),
                columnTitle: (
                  <Tooltip title="Tick what the email got right">
                    <span>Use</span>
                  </Tooltip>
                ),
              }
            : undefined
        }
        columns={[
          {
            title: 'Field',
            dataIndex: 'label',
            key: 'label',
            width: 130,
            // Why a row was weighed as minor, where it was: "Within 2% of the record", "Already
            // decided on 12 Sep". It is the reason the row starts unticked, and a reviewer can
            // only disagree with a reason they can read.
            render: (label: string, row: FieldDiff) => (
              <>
                <div>
                  {label}
                  {row.minor && (
                    <Tag style={{ marginInlineStart: 6, fontSize: 11 }}>minor</Tag>
                  )}
                </div>
                {row.note && (
                  <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                    {row.note}
                  </Typography.Text>
                )}
              </>
            ),
          },
          {
            title: 'On file',
            dataIndex: 'current',
            key: 'current',
            width: 120,
            render: (v: string) => <Typography.Text delete={false}>{v ?? '—'}</Typography.Text>,
          },
          {
            title: 'The email says',
            dataIndex: 'incoming',
            key: 'incoming',
            width: 130,
            render: (v: string) => <Typography.Text strong>{v ?? '—'}</Typography.Text>,
          },
          {
            title: (
              <Tooltip title="Neither side right? Type what the record should say, and that is what is written.">
                <span>Write instead</span>
              </Tooltip>
            ),
            key: 'correction',
            render: (_: unknown, row: FieldDiff) =>
              editable ? (
                <Correction
                  row={row}
                  value={edits[row.field] ?? ''}
                  reading={item.payload?.vessel}
                  onChange={(next) => onEdit(row.field, next)}
                />
              ) : null,
          },
        ]}
      />

      {typeAsWritten?.trim() && (
        <Typography.Paragraph type="secondary" style={{ fontSize: 12, margin: '8px 0 0' }}>
          Type as written in the email: <Typography.Text>{typeAsWritten}</Typography.Text> — not
          compared; her type on file is{' '}
          <Typography.Text>{vessel?.vesselType ?? 'not set'}</Typography.Text>.
        </Typography.Paragraph>
      )}

      {filled.length > 0 && (
        <>
          <Divider style={{ margin: '16px 0 8px' }} />
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Already filled in, because the record held nothing there:{' '}
            {filled.join(', ')}
          </Typography.Text>
        </>
      )}
    </>
  );
}

/**
 * One row's third answer, and the unit button for the two rows that need one.
 *
 * <b>The box.</b> Empty means "write what the email said", which is the common answer and stays
 * a single click. Type in it and that is what goes into the column instead - the value is read
 * into the field's own type on the server, so a draft typed as "7.9" lands as a number and
 * "abt 7.9" comes back as a sentence rather than being silently skipped.
 *
 * <b>The unit button, and why it is only on grain and bale.</b> Circulars write cbm and cbft in
 * the same week, thirty-five apart, and often write neither, so the API reads the unit off the
 * ship's size (see CapacityUnits). Where her size cannot decide - no deadweight anywhere, or a
 * figure absurd in both units - it takes the label the text wrote, and a broker who typed "cbm"
 * over a column of cubic feet has then put the error in the record. This says which unit the
 * figure was read in and lets the reviewer say it was the other one; the converted value drops
 * into the box, so what is written is the same correction any other row would send.
 *
 * No unit button on the rest of the table: a deadweight is in tonnes and a draft is in metres,
 * and there is nothing to disagree about.
 */
function Correction({
  row,
  value,
  reading,
  onChange,
}: {
  row: FieldDiff;
  value: string;
  reading?: Record<string, unknown>;
  onChange: (value: string) => void;
}) {
  const current = readAs(row, reading);
  const other = otherReading(row, reading);
  // What the box would write if it were filled in: the typed value, else the email's.
  const effective = (value || row.incoming || '').trim();
  const chosenUnit =
    current && other ? (effective === other.value ? other.unit : current) : undefined;

  return (
    <Space direction="vertical" size={4} style={{ width: '100%' }}>
      <Input
        size="small"
        allowClear
        value={value}
        placeholder={row.incoming ?? ''}
        onChange={(e) => onChange(e.target.value)}
      />
      {isCapacityField(row.field) && current && other && (
        <Tooltip
          title={`The email printed this figure without a unit the ship's size could settle. It was read as ${
            current === 'm3' ? 'cubic metres' : 'cubic feet'
          } — pick the other one and the converted value goes in the box.`}
        >
          <Segmented
            size="small"
            value={chosenUnit}
            options={[
              { label: 'm³', value: 'm3' },
              { label: 'cbft', value: 'cbft' },
            ]}
            onChange={(unit) =>
              // Back to the email's own reading when the original unit is picked again, which
              // clears the correction rather than pinning a re-multiplied figure.
              onChange(unit === current ? '' : other.value)
            }
          />
        </Tooltip>
      )}
    </Space>
  );
}

/**
 * How she was identified, ranked.
 *
 * <b>The three are not equally good and the screen has to say so.</b> An IMO is the only
 * identifier that survives a rename, so a hit on it is as close to certain as this gets. A
 * current-name match is exact but a name can be re-used — an owner scraps a ship and gives
 * the name to the next one. A former-name match is the one to look at twice: it is usually
 * right, and it is right for a reason the reader cannot see from the row, because the record
 * comes back called something else entirely.
 *
 * An unrecognised value is printed as it stands rather than dropped — items raised before
 * this was a code carry an English sentence, and showing it is better than showing nothing.
 */
const MATCH_META: Record<string, { label: string; colour: string; hint: string }> = {
  IMO: {
    label: 'Matched by IMO',
    colour: 'green',
    hint: 'Her IMO number, which is the only identifier that survives a rename. As certain as this gets.',
  },
  NAME: {
    label: 'Matched by name',
    colour: 'blue',
    hint: 'Her current name, exactly — no partial matching. A name can be re-used by a later ship, so the particulars below are worth a glance.',
  },
  EX_NAME: {
    label: 'Matched by a former name',
    colour: 'gold',
    hint: 'The email used a name she used to carry. Usually right — that is what former names are for — but check the particulars: the record is called something else.',
  },
  LOOKUP_IMO: {
    label: 'Identified by IMO from the web',
    colour: 'green',
    hint: 'Nothing here answered to the name in the email, so she was searched for — and the IMO that came back is already on this ship. Two records carrying one IMO are one hull, so this is her under a name nobody here recognised. What is worth your eye is whether the source was talking about this email’s ship: the card below shows how confident that match was.',
  },
};

/**
 * One particular, as every card on this screen prints it.
 *
 * Shared rather than repeated because two cards here show a hull's figures — the matched
 * record and each hull on a shortlist — and they are read against each other. A dash in one
 * and a blank in the other for the same missing draft would look like a difference between
 * the ships rather than between two bits of rendering.
 *
 * A boolean is spelled out: `false` printed as "false" beside "6,977 t" reads as a figure
 * nobody recognises, and these columns are three-valued anyway — null is "not on file".
 */
export function particular(value: unknown, unit?: string): string {
  if (value === null || value === undefined || value === '') return '—';
  const shown = typeof value === 'boolean' ? (value ? 'yes' : 'no') : String(value);
  return unit ? `${shown} ${unit}` : shown;
}

/**
 * The ship as she stands, before anything is written to her.
 *
 * <b>Why this is here at all.</b> The table underneath lists only what disagrees, which is
 * the decision but not the context: three rows of numbers with no ship attached. Accepting
 * them overwrites a real record, and the reader has to be able to see which record —
 * her name, her IMO, and enough of her particulars to recognise her — and how confident the
 * identification was. A wrong match is not a wrong number; it is one owner's ship wearing
 * another owner's data, and this block is where that gets caught.
 *
 * Disputed fields are tagged rather than hidden, so the eye joins this block to the table.
 */
function OnFile({
  vessel,
  owner,
  matchedBy,
  disputed,
  onOpenVessel,
}: {
  vessel?: VesselResponse;
  owner?: string;
  matchedBy?: string;
  disputed: Set<string>;
  /** Her whole record, over this drawer. */
  onOpenVessel: () => void;
}) {
  const match = matchedBy ? MATCH_META[matchedBy] : undefined;

  const row = (field: string, label: string, value: unknown, unit?: string) => ({
    key: field,
    label,
    value: particular(value, unit),
    disputed: disputed.has(field),
  });

  const rows = vessel
    ? [
        row('deadweightTonnage', 'DWT', vessel.deadweightTonnage, 't'),
        row('deadweightCargoCapacity', 'DWCC', vessel.deadweightCargoCapacity, 't'),
        row('maximumDraft', 'Draft', vessel.maximumDraft, 'm'),
        row('yearBuilt', 'Built', vessel.yearBuilt),
        row('vesselType', 'Type', vessel.vesselType),
        row('flag', 'Flag', vessel.flag),
        row('geared', 'Geared', vessel.geared),
        row('gearDescription', 'Gear', vessel.gearDescription),
        row('holds', 'Holds', vessel.holds),
        row('hatches', 'Hatches', vessel.hatches),
        row('grainCapacityM3', 'Grain', vessel.grainCapacityM3, 'm3'),
        row('baleCapacityM3', 'Bale', vessel.baleCapacityM3, 'm3'),
        row('grainFitted', 'Grain fitted', vessel.grainFitted),
        row('timberFitted', 'Timber fitted', vessel.timberFitted),
        row('imoFitted', 'IMO fitted', vessel.imoFitted),
        row('iceClass', 'Ice class', vessel.iceClass),
      ]
    : [];

  return (
    <Card size="small" style={{ marginBottom: 16 }}>
      <Space direction="vertical" size={8} style={{ width: '100%' }}>
        <Space wrap size={8} align="center">
          {/* Her name is the way into her record. The rows below are the particulars in
              dispute, which is the decision but not always enough to make it: whether this
              is even the right ship is usually settled by her positions, her former names
              and who is on her, and those are a screen rather than three numbers. */}
          {vessel ? (
            <Typography.Link strong style={{ fontSize: 16 }} onClick={onOpenVessel}>
              {vessel.name}
            </Typography.Link>
          ) : (
            <Typography.Text strong style={{ fontSize: 16 }}>
              —
            </Typography.Text>
          )}
          {vessel?.imoNumber ? (
            <Tag>IMO {vessel.imoNumber}</Tag>
          ) : (
            <Tooltip title="No IMO on this record, so she cannot have been matched by one — the name did it, and her particulars below are the only other check available.">
              <Tag color="default">no IMO on file</Tag>
            </Tooltip>
          )}
          {match ? (
            <Tooltip title={match.hint}>
              <Tag color={match.colour}>{match.label}</Tag>
            </Tooltip>
          ) : (
            matchedBy && <Tag>{matchedBy}</Tag>
          )}
        </Space>

        {owner && (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Owner: {owner}
          </Typography.Text>
        )}

        {vessel?.exNames && vessel.exNames.length > 0 && (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Formerly: {vessel.exNames.map((e) => e.name).join(', ')}
          </Typography.Text>
        )}

        {vessel ? (
          <Descriptions
            size="small"
            column={{ xs: 1, sm: 2, md: 3 }}
            items={rows.map((r) => ({
              key: r.key,
              label: r.label,
              children: r.disputed ? (
                <Tooltip title="The email disagrees about this one — see the table below.">
                  <Space size={4}>
                    <Typography.Text>{r.value}</Typography.Text>
                    <Tag color="orange" style={{ marginInlineEnd: 0 }}>
                      differs
                    </Tag>
                  </Space>
                </Tooltip>
              ) : (
                r.value
              ),
            }))}
          />
        ) : (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Loading her record…
          </Typography.Text>
        )}

        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          Her position has already been filed — this is only about what she is.
        </Typography.Text>
      </Space>
    </Card>
  );
}
