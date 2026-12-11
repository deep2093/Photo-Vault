# Household protocol (Phase 3)

How phones share one family on one drive without a server. Code: `:core:household` (`HouseholdStore`),
over `:core:drive` (`DriveFileSystem`), with the SMB version in `:core:smb` (`SmbDriveFileSystem`).

## The one rule every write follows

The drive offers one safe step: **create a file only if that name doesn't exist yet**
(`DriveFileSystem.createNew`). On SMB it writes a temp file `.pv-tmp-<random>` and renames it into place
without replacing, so a reader never sees half a file and two phones can never both win.
Nothing in `system/household/` is ever overwritten.

## Files

```
PhotoVault/
  system/
    household/v000001.json   first version of the family
    household/v000002.json   each change is a new version; the newest readable one counts
    requests/<device-id>.json a phone asking to join
  users/<user-id>/
    originals/  videos/  manifests/  thumbnails/  recently-deleted/
  deleted-people/<time>-<user-id>/      a deleted backup, kept for 30 days (see "Deleted people")
  deleted-people/<time>-<user-id>.json  its note: whose it was and when it was deleted
```

- A household file holds: format version, household ID, revision, owner's user ID, the owner PIN hash,
  settings, and the members with their phones and space limits.
- Display names and limits live only in the household file; folder names are random user IDs.
- The newest 20 versions are kept, older ones removed. A version that can't be read is skipped, so a damaged
  newest file falls back to the one before.
- A newer format version than the app understands is refused, never rewritten.

## Changing the family

1. Read the newest version N.
2. Apply the change in memory.
3. `createNew("v<N+1>.json")`. If another phone made N+1 first, go back to 1 (up to 8 tries).

Six phones joining at once all end up in the family exactly once (`HouseholdStoreTest`).

## Setup and joining

- **First phone:** creates the family as `v000001`. If that file already exists, setup stops and offers
  to join instead.
- **Other phones:** write `requests/<device-id>.json` as "I'm new: <name>" or "I'm <existing person>".
  With **Approve new phones** on (default), the owner approves or declines on the Family page; with it off,
  a new person's phone is added straight away.
- **Another device of someone already in the family (18 Nov):** it always waits, even with approval off,
  because it will see that person's backups. Second pass, same day: it asks **that person**, on any of their
  own devices (Family pop-up, checked every 30 s while Family is open there), not the owner. Both screens show
  the same six-digit code (from the request's device id, person and time); the person approves only if they
  match. No owner PIN is needed (`HouseholdStore.approveOwnDevice` / `declineOwnDevice` check the approving
  device belongs to the person joined). The owner gets no pop-up for these, can still approve one with the PIN
  for someone who has lost their only other device, and is told on their Family page when anyone adds one.
  The person's device can also send their private key to the new one (the A1 key request, answered with its
  own key instead of a helper copy), so no recovery words are needed. When approving, the owner chooses **View only**
  (it sees all of that person's backups but deletes only the ones it made itself; stored as `viewOnly` on the
  device) or **View and delete**. The owner can change it later on the person's page. Devices added before
  18 Nov read as View and delete, as before. The person's other devices show a note when a device is added.
- Each person's folders are created when they are added.
- **A lost or replaced owner phone (23 Oct):** a phone that chooses the owner and enters the **owner PIN** joins
  as the owner straight away, even with approval on (nobody else could approve it), then removes the lost
  phone in Family. Without the PIN it only asks to join and waits for another of the owner's phones; even
  with approval off, nobody joins as the owner unapproved. The owner PIN is required when a family is
  created; an owner without one is asked to set it. Wrong PINs count towards the same lock-out.

## Owner controls

Owner-only: approve or decline phones, change anyone's space, remove a person or a phone, the two settings
below, the default space and the owner PIN. Settings → Family shows them; others see them read-only.

| Setting | Default | What it does |
| --- | --- | --- |
| Owner PIN | On | Asks for the PIN before any owner action. Unlocked for 5 minutes at a time. Turning this off stops the asking but keeps the PIN for an owner's new phone |
| Approve new phones | On | New phones wait for the owner |
| Space for new people | 100 GB | Starting limit for each new person (1 GB to 100,000 GB) |

- The PIN is 4 to 8 digits, stored as PBKDF2-SHA256 (120,000 rounds, random 16-byte salt) in the household
  file. Wrong PINs lock for 30 seconds after 5 tries, doubling up to 15 minutes.
- Removing a person keeps their photos on the drive unless the owner also chooses "delete backup" (below); their place in
  the family goes, their Family Album additions leave the album, and any `users/<anyone>/keys/helper-<them>.bin`
  (spare Private keys left for them to help with) are deleted (16 Nov). A removed phone forgets the drive's details
  the next time it reads a newer family file (never on an older copy). The owner can't be removed, and a phone
  can't remove itself. A phone taken off a person who stays in the family counts as removed too.
- **Roles (16 Nov):** each member has `role`: `CAN_ADD` (default; families from before roles read as this) or
  `VIEW_ONLY`. It only covers the Family Album: View only sees it but can't add new photos (earlier additions stay
  and they can take those out). Everyone still backs up their own phone. The owner always can add; owner-only, with
  the PIN, like other owner actions.
- Space limits are enforced by backup (Phase 4). Phase 3 shows them and how much each folder uses.

## Deleted people (A1, 11 Dec 2026)

"Delete backup", when someone leaves, is removed or closes the family, deletes nothing at once. Code: `DeletedPeople`.

- The note is written first, then the whole `users/<user-id>` folder moves to `deleted-people/` in one step. Only then
  does the person leave the family. If the folder can't move (a file in it is open, the drive is out of reach), nothing
  changes; if leaving the family then fails, the folder goes back.
- The owner can bring it back from Storage for 30 days, with the PIN. The owner's phone then deletes it for good, but only
  a folder whose note matches; anything else waits for the owner. "Delete now" needs the PIN and the word DELETE.
- Deleting for good first renames the folder to `<time>-<user-id>.purging`, so it can't be brought back half deleted. The
  lists of what was backed up go last and the note goes at the very end. It never goes into a link (seen on Windows
  drives; Samba shows a link as an ordinary folder): a backup with one stays listed until the link is taken away from a
  computer.
- A phone that is backing up when its person's folder moves stops (docs/BACKUP_PROTOCOL.md). One with a version from
  before 11 Dec 2026, or one that starts a backup in the moment between the move and the person leaving the family, can
  still write to `users/<user-id>` afterwards. Bring back sets that aside, brings the backup back, then puts the two
  together, never over anything. It does this only for someone who is no longer in the family. What can't be put
  together stays in `deleted-people/` without a note, so it is never deleted by itself.
- Bringing a backup back doesn't connect it to the person again: someone who rejoins gets a new ID and a new folder.

## What this protects against, and what it doesn't

The PIN and owner checks stop **casual changes from inside the app**. They are not security against someone
with the drive password: they can edit the files on the drive from a computer. See SECURITY_MODEL.md.
