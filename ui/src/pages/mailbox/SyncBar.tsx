import { Alert, Badge, Button, Card, Divider, Tooltip, Typography } from 'antd';
import { SyncOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import type { CirculationToday } from '../../api/types';
import { SendingTodayTags } from '../../components/SendingToday';

/** Today shows a time, this year a date, anything older the year too. */
export function RelativeDate({ value }: { value: string }) {
  const d = dayjs(value);
  const format = d.isSame(dayjs(), 'day')
    ? 'HH:mm'
    : d.isSame(dayjs(), 'year')
      ? 'D MMM HH:mm'
      : 'D MMM YYYY';
  return (
    <Tooltip title={d.format('YYYY-MM-DD HH:mm')}>
      <span>{d.format(format)}</span>
    </Tooltip>
  );
}

/** The muted, small type the bar's supporting facts are set in. */
const BAR_NOTE: React.CSSProperties = { fontSize: 12 };

/**
 * What the sync is doing, and why it is not doing it.
 *
 * <p>Shown above the mail rather than tucked into a settings screen: an inbox that stopped
 * syncing three days ago looks exactly like an inbox where nothing has arrived, and the
 * whole tab is misleading until that is said out loud.
 *
 * <p>A healthy mailbox says so in a strip built like the rest of the tab — the same Card as
 * the rail and the table, one line of quiet type, the fetch control at the end of it. It was
 * a green success Alert, which is the wrong shape twice over: an Alert is a thing that has
 * happened and wants reading, and "the mail is arriving normally" is the permanent state of
 * this tab, so it shouted a colour at the top of the page all day and left Fetch now hanging
 * off the side of it as an alert's afterthought rather than as the tab's own control.
 *
 * <p>The Alerts are kept for the two states that really are alerts — not configured, and the
 * last pass failed — and now sit under the strip, so the fetch button is in one place whether
 * or not anything is wrong.
 */
export function SyncBar({
  status,
  today,
  onSync,
  syncing,
}: {
  today?: CirculationToday;
  status?: import('../../api/types').MailboxStatus;
  onSync: () => void;
  syncing: boolean;
}) {
  if (!status) return null;

  const failed = status.lastStatus === 'FAILED';
  const dot = !status.configured ? 'default' : syncing ? 'processing' : failed ? 'error' : 'success';
  const every = Math.round(status.pollIntervalMs / 60000);

  return (
    // A column rather than a fragment: the strip and an alert under it are two blocks, and
    // the page's own Space cannot see inside a component to put a gap between them.
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <Card size="small" styles={{ body: { padding: '6px 12px' } }}>
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 12,
            rowGap: 6,
            flexWrap: 'wrap',
            minWidth: 0,
          }}
        >
          {/* The state of the mailbox as a dot beside its own address: it is either fine,
              working, or broken, and that is one glyph's worth of information. */}
          <Badge status={dot} />
          <Typography.Text strong ellipsis style={{ maxWidth: 240 }}>
            {status.username ?? 'Mailbox'}
          </Typography.Text>

          <Divider type="vertical" style={{ margin: 0, height: 16 }} />

          <Tooltip title="Every folder in the mailbox is mirrored; the rail on the left is that tree">
            <Typography.Text type="secondary" style={BAR_NOTE}>
              {status.folderCount} folder{status.folderCount === 1 ? '' : 's'}
            </Typography.Text>
          </Tooltip>
          <Typography.Text type="secondary" style={BAR_NOTE}>
            {status.unread} unread of {status.totalMessages}
          </Typography.Text>

          {/* The day's outgoing volume, on the tab where the replies that swell it are
              written. The same tags the Circulars and Settings tabs show, from the same
              query — three places quoting one number rather than three counting it. */}
          <Divider type="vertical" style={{ margin: 0, height: 16 }} />
          <SendingTodayTags today={today} />

          {/* Pushes the fetch control to the far end, where the eye is not passing over it
              on the way to the mail. */}
          <span style={{ flex: 1, minWidth: 24 }} />

          <Typography.Text type="secondary" style={BAR_NOTE}>
            {syncing ? (
              'reading the mailbox…'
            ) : status.lastSyncAt ? (
              <>
                fetched <RelativeDate value={status.lastSyncAt} /> · {status.lastStored} new of{' '}
                {status.lastFetched} read
              </>
            ) : (
              'not fetched yet'
            )}
          </Typography.Text>

          <Tooltip
            title={
              status.configured
                ? `Read the mailbox now. It is read on its own every ${every} min.`
                : 'Not configured — see below'
            }
          >
            {/* Ghost rather than solid: it is the tab's own control and should look like one,
                but nothing here needs doing — the mail arrives without it being pressed. The
                icon spins in place instead of the button going into antd's loading state,
                which would swap the icon for a spinner and shift the label as it did so. */}
            <Button
              type="primary"
              ghost
              icon={<SyncOutlined spin={syncing} />}
              disabled={!status.configured || syncing}
              onClick={onSync}
            >
              {syncing ? 'Fetching…' : 'Fetch now'}
            </Button>
          </Tooltip>
        </div>
      </Card>

      {!status.configured && (
        <Alert
          type="warning"
          showIcon
          message="The mailbox is not being read"
          description={
            // A personal mailbox is set up on the Settings tab; only the server's own is a
            // matter of environment variables, and its missing list names them.
            status.missingSettings.some((m) => m.includes('Settings')) ? (
              <>
                Still needed: {status.missingSettings.join(', ')}. Add your mailbox on the{' '}
                <a href="/settings">Settings</a> tab. Until then this tab shows whatever was synced before.
              </>
            ) : (
              <>
                Set {status.missingSettings.join(', ')} in <code>.env</code> and restart the api
                container. Until then this tab shows whatever was synced before.
              </>
            )
          }
        />
      )}

      {status.configured && failed && (
        <Alert
          type="error"
          showIcon
          message={`Last sync failed — ${dayjs(status.lastSyncAt).format('YYYY-MM-DD HH:mm')}`}
          description={status.lastError}
        />
      )}
    </div>
  );
}
