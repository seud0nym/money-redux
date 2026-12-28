import { Link } from 'react-router-dom'
import classes from './ViewLinks.module.css'

export interface ViewLink {
  to: string
  label: string
  current: boolean
}

/** Links between the views of one page, each view with its own address. */
export function ViewLinks({ label, links }: { label: string; links: ViewLink[] }) {
  return (
    <nav aria-label={label} className={classes.links}>
      {links.map((l) => (
        <Link
          key={l.to}
          to={l.to}
          className={classes.link}
          aria-current={l.current ? 'page' : undefined}
        >
          {l.label}
        </Link>
      ))}
    </nav>
  )
}
