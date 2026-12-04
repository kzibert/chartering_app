import {
  Alert,
  Empty,
  Table,
  Typography,
} from 'antd';
import type {
  FieldDiff,
  IntakeItemResponse,
} from '../../api/intake';

/**
 * A cargo that looks like one already in hand.
 *
 * A merge fills the existing cargo's empty fields and leaves every disagreement alone — the
 * two readings are two brokers describing one enquiry and neither of them is the charterer,
 * so there is no reason to believe the second over the first. The differences are shown
 * rather than hidden, because "these two firms are quoting different numbers" is itself
 * worth knowing and would be invisible if one had silently won.
 */
export function CargoMergeBody({ item }: { item: IntakeItemResponse }) {
  const reasons = item.payload?.reasons ?? [];
  const wouldFill = item.payload?.wouldFill ?? [];
  const differing = item.payload?.differing ?? [];

  return (
    <>
      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
        message={`Looks like: ${item.payload?.candidateLabel ?? 'a cargo already in hand'}`}
        description={
          reasons.length > 0 ? (
            <ul style={{ margin: '4px 0 0 16px', padding: 0 }}>
              {reasons.map((r) => (
                <li key={r}>{r}</li>
              ))}
            </ul>
          ) : undefined
        }
      />

      {wouldFill.length > 0 && (
        <Typography.Paragraph style={{ marginBottom: 12 }}>
          Merging would fill in: <Typography.Text strong>{wouldFill.join(', ')}</Typography.Text>
        </Typography.Paragraph>
      )}

      {differing.length > 0 && (
        <>
          <Typography.Title level={5} style={{ marginBottom: 8 }}>
            These differ — the cargo keeps what it has
          </Typography.Title>
          <Table<FieldDiff>
            rowKey={(d) => d.field}
            size="small"
            pagination={false}
            dataSource={differing}
            columns={[
              { title: 'Field', dataIndex: 'label', key: 'label', width: 170 },
              { title: 'On file', dataIndex: 'current', key: 'current' },
              { title: 'This email', dataIndex: 'incoming', key: 'incoming' },
            ]}
          />
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            Both readings stay visible: the merged cargo lists every broker who has sent it.
          </Typography.Text>
        </>
      )}

      {wouldFill.length === 0 && differing.length === 0 && (
        <Empty description="The cargo on file already holds everything this email said." />
      )}
    </>
  );
}
