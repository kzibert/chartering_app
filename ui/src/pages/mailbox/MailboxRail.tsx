import { Badge, Tag, Tooltip, Typography } from 'antd';
import {
  DeleteOutlined,
  EditOutlined,
  FolderOutlined,
  InboxOutlined,
  SendOutlined,
  StopOutlined,
} from '@ant-design/icons';
import type { DataNode } from 'antd/es/tree';
import dayjs from 'dayjs';
import type { MailServerFolder } from '../../api/types';

/**
 * Which folder the rail is showing.
 *
 * <p>Four cases, because there are two kinds of folder and they are different axes. A
 * {@code server} scope is a folder in the mailbox itself — where Zoho's own filters put the
 * message on arrival. A number is one of the app's folders, and 'inbox' is the mail no app
 * rule has claimed; neither of those says anything about where the mail server keeps it.
 * 'all' spans the lot. The API takes them as imapFolder, folderId, unfiled=true and nothing.
 *
 * <p>The string cases are kept as bare strings rather than tidied into one shape because
 * they are what is already in localStorage from before the server folders existed.
 */
export type Scope = 'all' | 'inbox' | number | { server: string };

/** The scope as the API's imapFolder parameter, and nothing at all when it is not one. */
export function serverScope(scope: Scope): string | undefined {
  return typeof scope === 'object' ? scope.server : undefined;
}

/** A heading over a section of the rail, with the section's reason for existing behind it. */
export function RailSection({ title, hint }: { title: string; hint: string }) {
  return (
    <div style={{ padding: '10px 12px 4px', borderTop: '1px solid rgba(5,5,5,0.06)' }}>
      <Tooltip title={hint}>
        <Typography.Text type="secondary" style={{ fontSize: 11, letterSpacing: 0.4 }}>
          {title.toUpperCase()}
        </Typography.Text>
      </Tooltip>
    </div>
  );
}

/**
 * The icon for a server folder, taken from IMAP's SPECIAL-USE rather than from its name —
 * the names are in whatever language the mailbox was set up in, and on this one the four
 * system folders are Черновики, Отправленные, Спам and Корзина.
 */
function serverIcon(f: MailServerFolder) {
  switch (f.specialUse) {
    case 'INBOX':
      return <InboxOutlined />;
    case 'SENT':
      return <SendOutlined />;
    case 'DRAFTS':
      return <EditOutlined />;
    case 'JUNK':
      return <StopOutlined />;
    case 'TRASH':
      return <DeleteOutlined />;
    default:
      return <FolderOutlined />;
  }
}

/**
 * The flat list the API returns, assembled into the tree the rail draws.
 *
 * Parents are matched by name, and a folder whose parent is missing from the list — an
 * unselectable branch the server declined to report, say — is hoisted to the top rather than
 * dropped. A folder that cannot be drawn is a folder whose mail cannot be reached.
 */
export function toTree(folders: MailServerFolder[]) {
  const byName = new Map(folders.map((f) => [f.fullName, f]));
  const children = new Map<string, MailServerFolder[]>();
  const roots: MailServerFolder[] = [];

  for (const f of folders) {
    const parent = f.parentName && byName.has(f.parentName) ? f.parentName : null;
    if (parent) {
      children.set(parent, [...(children.get(parent) ?? []), f]);
    } else {
      roots.push(f);
    }
  }

  const node = (f: MailServerFolder): DataNode => ({
    key: f.fullName,
    // A folder that holds no mail of its own is a branch of the tree, not a place to look:
    // letting it be picked would show an empty table and read as a folder that had lost its
    // contents.
    selectable: f.selectable,
    icon: serverIcon(f),
    title: <ServerRailLabel folder={f} />,
    children: (children.get(f.fullName) ?? []).map(node),
  });
  return roots.map(node);
}

/**
 * One server folder in the rail: its name, the unread badge, and — behind the tooltip — how
 * much of it has actually been synced.
 *
 * The two numbers are worth keeping apart. The badge counts unread mail the app holds; the
 * server's own count is what the folder holds in the mailbox. A first sync reaches back
 * thirty days and drains a backlog over several polls, so "26 there, 18 here" is a normal
 * state, and a rail that quietly showed only the second number would be lying by omission.
 */
function ServerRailLabel({ folder }: { folder: MailServerFolder }) {
  const behind =
    folder.serverTotal != null && folder.serverTotal > folder.total
      ? folder.serverTotal - folder.total
      : 0;

  const hint = [
    `${folder.total} synced${behind ? ` of ${folder.serverTotal} in the mailbox` : ''}`,
    folder.lastStatus === 'FAILED' ? `Last sync failed: ${folder.lastError}` : null,
    folder.lastSyncAt
      ? `Last read ${dayjs(folder.lastSyncAt).format('YYYY-MM-DD HH:mm')}`
      : 'Not read yet',
    folder.present ? null : 'No longer on the server — kept for the mail already synced',
  ]
    .filter(Boolean)
    .join(' · ');

  return (
    <Tooltip title={hint} mouseEnterDelay={0.4}>
      <span style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0 }}>
        <span
          style={{
            flex: 1,
            width: 0,
            overflow: 'hidden',
            textOverflow: 'ellipsis',
            whiteSpace: 'nowrap',
            textDecoration: folder.present ? undefined : 'line-through',
          }}
        >
          {folder.displayName}
        </span>
        {folder.lastStatus === 'FAILED' && <Tag color="error">!</Tag>}
        {folder.unread > 0 && <Badge count={folder.unread} size="small" overflowCount={999} />}
      </span>
    </Tooltip>
  );
}

/** A folder name with its unread count — the badge is the only thing that draws the eye. */
export function RailLabel({ name, unread }: { name: string; unread: number }) {
  return (
    <span style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
      <span>{name}</span>
      {unread > 0 && <Badge count={unread} size="small" overflowCount={999} />}
    </span>
  );
}
